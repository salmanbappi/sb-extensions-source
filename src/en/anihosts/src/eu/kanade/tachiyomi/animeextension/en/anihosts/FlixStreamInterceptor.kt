package eu.kanade.tachiyomi.animeextension.en.anihosts

import keiyoushi.source.stream.StreamInterceptor
import okhttp3.ConnectionPool
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.Source
import okio.buffer
import java.net.SocketTimeoutException
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * In-process [StreamInterceptor] for FlixCloud ("Kaze") streams — no NanoHTTPD
 * or ServerSocket required. Strips disguised WebP (12B) / PNG (8B) headers and
 * XOR-decrypts segment payloads on the fly using the live 16-byte mask scraped
 * from `flixcloud.cc/artplayer-new/hls.js`.
 */
class FlixStreamInterceptor(private val sourceHeaders: () -> Headers) : StreamInterceptor {

    private class Stream(val mask: ByteArray, val wPayload: String)

    private val streams: MutableMap<String, Stream> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Stream>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Stream>) = size > MAX_STREAMS
        },
    )

    private val proxyClient by lazy {
        OkHttpClient.Builder()
            .readTimeout(30.seconds)
            .connectTimeout(10.seconds)
            .connectionPool(ConnectionPool(30, 2, TimeUnit.MINUTES))
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun streamUrl(streamUrl: String, wPayload: String, mask: ByteArray): String {
        val url = if (isMasterPlaylist(streamUrl)) wrapInDecApi(streamUrl, wPayload) else streamUrl
        streams[keyOf(url.toHttpUrl())] = Stream(mask.takeIf { it.size == MASK_SIZE } ?: FALLBACK_MASK, wPayload)
        return url
    }

    override fun handles(url: HttpUrl): Boolean = isDecApiPlaylist(url) || keyOf(url) in streams

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url.toString()
        val proxyHeaders = sourceHeaders().newBuilder()
            .set("Accept", "*/*")
            .removeAll("Origin").removeAll("Referer")
            .removeAll("Sec-Fetch-Dest").removeAll("Sec-Fetch-Mode")
            .removeAll("Sec-Fetch-Site").removeAll("Accept-Encoding")
            .apply {
                if (url.contains(ENC_DEC_URL)) {
                    add("Origin", ENC_DEC_URL)
                    add("Referer", "$ENC_DEC_URL/")
                } else {
                    add("Origin", FLIX_CLOUD_URL)
                    add("Referer", "$FLIX_CLOUD_URL/")
                    add("Sec-Fetch-Dest", "empty")
                    add("Sec-Fetch-Mode", "cors")
                    add("Sec-Fetch-Site", "same-site")
                }
            }.build()

        return try {
            if (url.contains(".m3u8")) fetchPlaylist(request, proxyHeaders) else fetchSegment(request, proxyHeaders)
        } catch (e: SocketTimeoutException) {
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(503)
                .message("Service Unavailable")
                .body(e.toString().toResponseBody())
                .build()
        }
    }

    private fun fetchSegment(request: Request, proxyHeaders: Headers): Response {
        val response = proxyClient.newCall(request.newBuilder().headers(proxyHeaders).build()).execute()
        if (!response.isSuccessful) return response

        try {
            val source = response.body.source()
            val headerBytes = source.peek().run {
                request(13)
                buffer.readByteArray(minOf(buffer.size, 13L))
            }

            val headerSize = detectHeader(headerBytes)
            if (headerSize == 0) return response

            val originalLength = response.body.contentLength()
            val outputLength = if (originalLength > 0) originalLength - headerSize else -1L
            val mask = streams[keyOf(request.url)]?.mask ?: FALLBACK_MASK
            val body = FlixcloudSegmentSource(source, mask, headerSize)
                .buffer()
                .asResponseBody(SEGMENT_TYPE, outputLength)

            return response.newBuilder()
                .removeHeader("Content-Length")
                .header("Content-Type", SEGMENT_TYPE.toString())
                .body(body)
                .build()
        } catch (e: Exception) {
            response.close()
            throw e
        }
    }

    private fun fetchPlaylist(request: Request, proxyHeaders: Headers): Response {
        val url = request.url.toString()
        val stream = streams[keyOf(request.url)] ?: Stream(FALLBACK_MASK, request.url.queryParameter("w_payload").orEmpty())
        val upstream = request.newBuilder().headers(proxyHeaders).build()

        var response: Response? = null
        var attempt = 0
        while (response == null) {
            try {
                response = proxyClient.newCall(upstream).execute()
            } catch (e: SocketTimeoutException) {
                attempt++
                if (attempt >= 3) throw e
            }
        }
        if (!response.isSuccessful) return response

        val bodyText = response.body.string()
        val parentHttpUrl = if (url.contains(ENC_DEC_URL)) {
            request.url.queryParameter("url")?.toHttpUrl() ?: request.url
        } else {
            request.url
        }

        val resolve = { uri: String ->
            val resolved = ensureToken(parentHttpUrl.resolve(uri).toString(), url)
            val final = if (isMasterPlaylist(resolved)) wrapInDecApi(resolved, stream.wPayload) else resolved
            streams[keyOf(final.toHttpUrl())] = stream
            final
        }

        val modifiedText = bodyText.split("\n").joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> ""

                trimmed.startsWith("#") -> {
                    val cleanedLine = if (trimmed.startsWith("#EXT-X-STREAM-INF")) fixBandwidth(trimmed) else trimmed
                    val uri = URI_REGEX.find(cleanedLine)?.groupValues?.get(1).orEmpty()
                    if (uri.isNotEmpty()) cleanedLine.replace(URI_REGEX) { "URI=\"${resolve(uri)}\"" } else cleanedLine
                }

                else -> resolve(trimmed)
            }
        }

        return response.newBuilder()
            .removeHeader("Content-Length")
            .removeHeader("Content-Encoding")
            .body(modifiedText.toResponseBody(PLAYLIST_TYPE))
            .build()
    }

    private fun fixBandwidth(line: String): String {
        val peakBw = BANDWIDTH_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull()
        val avgBw = AVERAGE_BANDWIDTH_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull()
        if (peakBw == null || peakBw >= 100_000L) return line
        val finalBw = if (avgBw != null && avgBw > 100_000L) avgBw else peakBw * 1000L
        return line.replace(BANDWIDTH_REGEX, "BANDWIDTH=$finalBw")
    }

    private fun isDecApiPlaylist(url: HttpUrl) = url.host == ENC_DEC_HOST && url.encodedPath.endsWith("/parse-flixcloud")

    private fun keyOf(url: HttpUrl): String {
        val target = if (isDecApiPlaylist(url)) url.queryParameter("url")?.toHttpUrlOrNull() ?: url else url
        return target.host + target.encodedPath.substringBeforeLast('/') + "/"
    }

    companion object {
        const val FLIX_CLOUD_URL = "https://flixcloud.cc"
        const val ENC_DEC_URL = "https://enc-dec.app"
        const val DEC_API = "$ENC_DEC_URL/api"
        private const val ENC_DEC_HOST = "enc-dec.app"
        private const val MASK_SIZE = 16
        private const val MAX_STREAMS = 64

        val FALLBACK_MASK: ByteArray = intArrayOf(
            154, 4, 240, 121, 152, 64, 66, 134,
            171, 146, 230, 91, 224, 136, 95, 149,
        ).map { it.toByte() }.toByteArray()

        private val SEGMENT_TYPE = "video/mp2t".toMediaType()
        private val PLAYLIST_TYPE = "application/vnd.apple.mpegurl".toMediaType()

        private val URI_REGEX = Regex("""URI="(.*?)"""")
        private val BANDWIDTH_REGEX = Regex("""BANDWIDTH=(\d+)""")
        private val AVERAGE_BANDWIDTH_REGEX = Regex("""AVERAGE-BANDWIDTH=(\d+)""")

        private fun isMasterPlaylist(url: String) = !url.contains(ENC_DEC_URL) && url.contains(".m3u8") && (
            url.contains("master.m3u8") ||
                (url.contains("flixcloud.cc") && !url.contains("audio.m3u8") && !url.contains("video.m3u8"))
            )

        fun wrapInDecApi(originalUrl: String, wPayload: String): String {
            if (originalUrl.contains(ENC_DEC_URL)) return originalUrl
            val encodedUrl = URLEncoder.encode(originalUrl, "UTF-8").replace("+", "%20")
            val encodedWPayload = URLEncoder.encode(wPayload, "UTF-8").replace("+", "%20")
            return "$DEC_API/parse-flixcloud?url=$encodedUrl&w_payload=$encodedWPayload"
        }

        private fun ensureToken(segmentUrl: String, parentUrl: String): String = try {
            val segHttpUrl = segmentUrl.toHttpUrl()
            var token: String? = segHttpUrl.queryParameter("token")
            if (token == null) {
                var currentUrl = parentUrl
                repeat(3) {
                    val httpUrl = currentUrl.toHttpUrl()
                    if (token == null) token = httpUrl.queryParameter("token")
                    if (token == null) {
                        val nestedUrl = httpUrl.queryParameter("url")
                        if (nestedUrl != null) currentUrl = nestedUrl
                    }
                }
            }
            segHttpUrl.newBuilder().apply {
                if (token != null && segHttpUrl.queryParameter("token") == null) {
                    addQueryParameter("token", token)
                }
            }.build().toString()
        } catch (_: Exception) {
            segmentUrl
        }

        private fun detectHeader(data: ByteArray): Int = when {
            data.size >= 12 &&
                data[0] == 0x52.toByte() && data[1] == 0x49.toByte() &&
                data[2] == 0x46.toByte() && data[3] == 0x46.toByte() &&
                data[8] == 0x57.toByte() && data[9] == 0x45.toByte() &&
                data[10] == 0x42.toByte() && data[11] == 0x50.toByte() -> 12

            data.size >= 8 &&
                data[0] == 0x89.toByte() && data[1] == 0x50.toByte() &&
                data[2] == 0x4E.toByte() && data[3] == 0x47.toByte() &&
                data[4] == 0x0D.toByte() && data[5] == 0x0A.toByte() &&
                data[6] == 0x1A.toByte() && data[7] == 0x0A.toByte() -> 8

            else -> 0
        }
    }
}

private class FlixcloudSegmentSource(
    upstream: Source,
    private val mask: ByteArray,
    private val skipBytes: Int,
) : ForwardingSource(upstream) {

    private val temp = Buffer()
    private var bytesSkipped = 0
    private var xorIndex = 0

    override fun read(sink: Buffer, byteCount: Long): Long {
        while (bytesSkipped < skipBytes) {
            val toSkip = (skipBytes - bytesSkipped).toLong()
            val skipped = super.read(Buffer(), toSkip)
            if (skipped == -1L) return -1L
            bytesSkipped += skipped.toInt()
        }

        val n = super.read(temp, byteCount)
        if (n == -1L) return -1L

        temp.readAndWriteUnsafe().use { cursor ->
            while (cursor.next() != -1) {
                val data = cursor.data!!
                for (i in cursor.start until cursor.end) {
                    data[i] = (data[i].toInt() xor mask[xorIndex++ and 15].toInt()).toByte()
                }
            }
        }
        sink.write(temp, n)
        return n
    }
}
