package eu.kanade.tachiyomi.animeextension.en.reanime

import android.util.Log
import keiyoushi.source.stream.StreamInterceptor
import okhttp3.ConnectionPool
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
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
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * In-process [StreamInterceptor] for FlixCloud streams:
 * - Fetches encrypted `.m3u8` playlists directly from `fetch*.flixcloud.cc` and decrypts
 *   them locally via Base64 + XOR with the 32-byte key from `w_payload`.
 * - Fetches `key.bin` directly with `Origin`/`Referer: https://flixcloud.cc/`.
 * - Serves AES-128 MPEG-TS segments directly (or strips fake WebP/PNG headers and XORs
 *   legacy masked payloads on the fly) with `Content-Type: video/mp2t`.
 */
class FlixStreamInterceptor(private val sourceHeaders: () -> Headers) : StreamInterceptor {

    private class Stream(val playlistKey: ByteArray, val mask: ByteArray)

    /** Each stream's state, keyed by the directory of its urls. */
    private val streams: MutableMap<String, Stream> = Collections.synchronizedMap(
        object : LinkedHashMap<String, Stream>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Stream>) = size > MAX_STREAMS
        },
    )

    // Dedicated client: 30s timeout, larger connection pool. DO NOT force HTTP/1.1 (causes 403s)
    private val proxyClient by lazy {
        OkHttpClient.Builder()
            .readTimeout(30.seconds)
            .connectTimeout(10.seconds)
            .connectionPool(ConnectionPool(30, 2, TimeUnit.MINUTES))
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    /** Registers a master playlist URL with its 32-byte WASM playlist key and optional segment XOR mask. */
    fun streamUrl(streamUrl: String, playlistKey: ByteArray, mask: ByteArray): String {
        streams[keyOf(streamUrl.toHttpUrl())] = Stream(
            playlistKey = playlistKey,
            mask = mask.takeIf { it.size == MASK_SIZE } ?: FALLBACK_MASK,
        )
        return streamUrl
    }

    override fun handles(url: HttpUrl): Boolean = keyOf(url) in streams

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url.toString()
        val proxyHeaders = sourceHeaders().newBuilder()
            .set("Accept", "*/*")
            .set("Origin", flixCloudUrl)
            .set("Referer", "$flixCloudUrl/")
            .set("Sec-Fetch-Dest", "empty")
            .set("Sec-Fetch-Mode", "cors")
            .set("Sec-Fetch-Site", "same-site")
            .removeAll("Accept-Encoding")
            .build()

        return try {
            when {
                url.contains(".m3u8") -> fetchPlaylist(request, proxyHeaders)
                url.contains("key.bin") -> proxyClient.newCall(request.newBuilder().headers(proxyHeaders).build()).execute()
                else -> fetchSegment(request, proxyHeaders)
            }
        } catch (e: SocketTimeoutException) {
            // 503 so the player retries the segment instead of failing completely
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(503)
                .message("Service Unavailable")
                .body(e.toString().toResponseBody())
                .build()
        }
    }

    /**
     * Streams a segment: AES-128 MPEG-TS segments disguised as `.webp`/`.png` pass through with
     * `Content-Type: video/mp2t`, while legacy fake-header segments have their WebP/PNG header
     * stripped and XOR payload decoded on the fly via [FlixcloudSegmentSource].
     */
    private fun fetchSegment(request: Request, proxyHeaders: Headers): Response {
        val response = proxyClient.newCall(request.newBuilder().headers(proxyHeaders).build()).execute()
        if (!response.isSuccessful) return response

        try {
            val source = response.body.source()

            // Up to 13 bytes: max 12-byte WebP header + 1 payload byte
            val headerBytes = source.peek().run {
                request(13)
                buffer.readByteArray(minOf(buffer.size, 13L))
            }

            val headerSize = detectHeader(headerBytes)
            if (headerSize == 0) {
                return response.newBuilder()
                    .header("Content-Type", SEGMENT_TYPE.toString())
                    .build()
            }

            val needsXor = headerBytes.size <= headerSize || headerBytes[headerSize] != 0x47.toByte()
            val originalLength = response.body.contentLength()
            val outputLength = if (originalLength > 0) originalLength - headerSize else -1L
            val mask = if (needsXor) streams[keyOf(request.url)]?.mask ?: FALLBACK_MASK else null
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
        val upstream = request.newBuilder().headers(proxyHeaders).build()

        var response: Response? = null
        var attempt = 0
        while (response == null) {
            try {
                response = proxyClient.newCall(upstream).execute()
            } catch (e: SocketTimeoutException) {
                attempt++
                if (attempt >= 3) throw e
                Log.w("ReAnime", "Manifest timeout, retrying... (Attempt $attempt/3)")
            }
        }
        if (!response.isSuccessful) return response

        val rawBody = response.body.string()
        val stream = streams[keyOf(request.url)] ?: return response.newBuilder()
            .removeHeader("Content-Length")
            .removeHeader("Content-Encoding")
            .body(rawBody.toResponseBody(PLAYLIST_TYPE))
            .build()

        val plain = runCatching { FlixWasm.decryptPlaylist(rawBody, stream.playlistKey) }.getOrDefault(rawBody)
        val baseUrl = request.url

        val register = { uri: String ->
            val resolved = baseUrl.resolve(uri)?.toString() ?: uri
            runCatching { streams[keyOf(resolved.toHttpUrl())] = stream }
            resolved
        }

        val modifiedText = plain.split("\n").joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> ""

                trimmed.startsWith("#") -> {
                    val cleanedLine = if (trimmed.startsWith("#EXT-X-STREAM-INF")) fixBandwidth(trimmed) else trimmed
                    val uri = URI_REGEX.find(cleanedLine)?.groupValues?.get(1).orEmpty()
                    if (uri.isNotEmpty()) cleanedLine.replace(URI_REGEX) { "URI=\"${register(uri)}\"" } else cleanedLine
                }

                else -> register(trimmed)
            }
        }

        // application/vnd.apple.mpegurl to match the CDN exactly
        return response.newBuilder()
            .removeHeader("Content-Length")
            .removeHeader("Content-Encoding")
            .body(modifiedText.toResponseBody(PLAYLIST_TYPE))
            .build()
    }

    /** Fix broken BANDWIDTH values so the player doesn't throttle the buffer. */
    private fun fixBandwidth(line: String): String {
        val peakBw = BANDWIDTH_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull()
        val avgBw = AVERAGE_BANDWIDTH_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull()
        if (peakBw == null || peakBw >= 100_000L) return line

        // Use average bandwidth if it's valid, else assume the provider forgot to convert Kbps to bps
        val finalBw = if (avgBw != null && avgBw > 100_000L) avgBw else peakBw * 1000L
        return line.replace(BANDWIDTH_REGEX, "BANDWIDTH=$finalBw")
    }

    /** Directory of [url]. */
    private fun keyOf(url: HttpUrl): String = url.host + url.encodedPath.substringBeforeLast('/') + "/"

    companion object {
        val flixCloudUrl = "https://flixcloud.cc"
        private const val MASK_SIZE = 16
        private const val MAX_STREAMS = 256

        private val FALLBACK_MASK = listOf(157, 42, 241, 71, 179, 142, 92, 112, 166, 25, 228, 59, 216, 98, 15, 197)
            .map { it.toByte() }
            .toByteArray()

        private val SEGMENT_TYPE = "video/mp2t".toMediaType()
        private val PLAYLIST_TYPE = "application/vnd.apple.mpegurl".toMediaType()

        private val URI_REGEX = Regex("URI=\"(.*?)\"")
        private val BANDWIDTH_REGEX = Regex("""BANDWIDTH=(\d+)""")
        private val AVERAGE_BANDWIDTH_REGEX = Regex("""AVERAGE-BANDWIDTH=(\d+)""")

        /**
         * Detect the fake image header type from the first bytes of a segment.
         *
         * Returns 12 for WebP (RIFF....WEBP), 8 for PNG signature, or 0 if
         * the data doesn't match either pattern (raw/AES-128 MPEG-TS passthrough).
         */
        private fun detectHeader(data: ByteArray): Int = when {
            data.size >= 12 &&
                data[0] == 0x52.toByte() && data[1] == 0x49.toByte() &&
                data[2] == 0x46.toByte() && data[3] == 0x46.toByte() &&
                data[8] == 0x57.toByte() && data[9] == 0x45.toByte() &&
                data[10] == 0x42.toByte() && data[11] == 0x50.toByte() -> 12

            // RIFF....WEBP
            data.size >= 8 &&
                data[0] == 0x89.toByte() && data[1] == 0x50.toByte() &&
                data[2] == 0x4E.toByte() && data[3] == 0x47.toByte() &&
                data[4] == 0x0D.toByte() && data[5] == 0x0A.toByte() &&
                data[6] == 0x1A.toByte() && data[7] == 0x0A.toByte() -> 8

            // PNG sig
            else -> 0
        }
    }
}

/**
 * Okio [Source] that strips a flixcloud segment's fake image header and optionally XOR-decrypts
 * the payload on the fly, in whatever chunks the network provides.
 *
 * @param upstream    The original OkHttp response body source.
 * @param mask        The 16-byte XOR mask (repeating), or null for header-strip passthrough.
 * @param skipBytes   Number of header bytes to skip (8 for PNG, 12 for WebP).
 */
private class FlixcloudSegmentSource(
    upstream: Source,
    private val mask: ByteArray?,
    private val skipBytes: Int,
) : ForwardingSource(upstream) {

    private val temp = Buffer()
    private var bytesSkipped = 0
    private var xorIndex = 0

    override fun read(sink: Buffer, byteCount: Long): Long {
        // Phase 1: skip the image header bytes (runs only on the first reads)
        while (bytesSkipped < skipBytes) {
            val toSkip = (skipBytes - bytesSkipped).toLong()
            val skipped = super.read(Buffer(), toSkip)
            if (skipped == -1L) return -1L
            bytesSkipped += skipped.toInt()
        }

        if (mask == null) {
            return super.read(sink, byteCount)
        }

        // Phase 2: read payload, XOR it in place, move it to sink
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
