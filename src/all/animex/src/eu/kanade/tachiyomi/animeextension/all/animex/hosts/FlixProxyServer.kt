package eu.kanade.tachiyomi.animeextension.all.animex.hosts

import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoHTTPD.Response.Status
import okhttp3.ConnectionPool
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import okio.ForwardingSource
import okio.Source
import okio.buffer
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.TimeUnit

class FlixProxyServer(
    private val headers: Headers,
    @Volatile private var playlistKey: ByteArray = ByteArray(0),
    private var segmentMask: ByteArray = ByteArray(0),
) : NanoHTTPD("127.0.0.1", 0) {

    private val playlistKeys: MutableMap<String, ByteArray> = Collections.synchronizedMap(
        object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>) = size > MAX_STREAMS
        },
    )

    fun updatePlaylistKey(newKey: ByteArray) {
        if (newKey.isNotEmpty() && !newKey.contentEquals(playlistKey)) {
            playlistKey = newKey
        }
    }

    fun registerStream(streamUrl: String, key: ByteArray) {
        if (key.isEmpty()) return
        updatePlaylistKey(key)
        runCatching { playlistKeys[keyOf(streamUrl.toHttpUrl())] = key }
    }

    fun updateSegmentMask(newMask: ByteArray) {
        if (!newMask.contentEquals(segmentMask)) {
            segmentMask = newMask
        }
    }

    private val proxyClient by lazy {
        OkHttpClient.Builder()
            .readTimeout(30, TimeUnit.SECONDS)
            .connectTimeout(10, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(30, 2, TimeUnit.MINUTES))
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun createProxyUrl(originalUrl: String, key: ByteArray? = null): String {
        if (key != null && key.isNotEmpty()) {
            registerStream(originalUrl, key)
        }
        val params = "url=${URLEncoder.encode(originalUrl, "UTF-8")}"
        return "http://127.0.0.1:$listeningPort/proxy?$params"
    }

    fun createSubtitleUrl(originalUrl: String): String {
        val ext = when {
            originalUrl.contains(".ass", ignoreCase = true) -> ".ass"
            originalUrl.contains(".vtt", ignoreCase = true) -> ".vtt"
            originalUrl.contains(".srt", ignoreCase = true) -> ".srt"
            else -> ""
        }
        val encodedUrl = URLEncoder.encode(originalUrl, "UTF-8")
        return "http://127.0.0.1:$listeningPort/sub$ext?url=$encodedUrl"
    }

    fun ensureToken(segmentUrl: String, parentUrl: String): String = try {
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

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        val params = session.parameters
        val url = params["url"]?.firstOrNull() ?: return newFixedLengthResponse(Status.BAD_REQUEST, "text/plain", "Missing url")

        return try {
            val isSubtitle = uri.startsWith("/sub") || url.contains(".ass", ignoreCase = true) || url.contains(".srt", ignoreCase = true) || url.contains(".vtt", ignoreCase = true)
            if (isSubtitle) {
                return serveSubtitle(url)
            }

            val isManifest = url.contains(".m3u8")

            val proxyHeaders = headers.newBuilder()
                .set("Accept", "*/*")
                .removeAll("Origin").removeAll("Referer")
                .removeAll("Sec-Fetch-Dest").removeAll("Sec-Fetch-Mode")
                .removeAll("Sec-Fetch-Site").removeAll("Accept-Encoding")
                .add("Origin", FLIX_CLOUD_URL)
                .add("Referer", "$FLIX_CLOUD_URL/")
                .add("Sec-Fetch-Dest", "empty")
                .add("Sec-Fetch-Mode", "cors")
                .add("Sec-Fetch-Site", "same-site")
                .build()

            if (!isManifest) {
                serveSegment(url, proxyHeaders)
            } else {
                serveManifest(url, proxyHeaders)
            }
        } catch (e: Exception) {
            val status = if (e is java.net.SocketTimeoutException) {
                Status.SERVICE_UNAVAILABLE
            } else {
                Status.INTERNAL_ERROR
            }
            newFixedLengthResponse(status, "text/plain", e.toString())
        }
    }

    private fun serveSubtitle(url: String): Response {
        val proxyHeaders = headers.newBuilder()
            .set("Accept", "*/*")
            .removeAll("Origin").removeAll("Referer")
            .removeAll("Sec-Fetch-Dest").removeAll("Sec-Fetch-Mode")
            .removeAll("Sec-Fetch-Site").removeAll("Accept-Encoding")
            .add("Origin", FLIX_CLOUD_URL)
            .add("Referer", "$FLIX_CLOUD_URL/")
            .build()

        val request = Request.Builder().url(url).headers(proxyHeaders).build()
        val response = proxyClient.newCall(request).execute()

        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            return newFixedLengthResponse(
                Status.lookup(code) ?: Status.INTERNAL_ERROR,
                "text/plain",
                "Subtitle CDN Error: $code",
            )
        }

        val body = response.body
        val contentType = when {
            url.contains(".ass", ignoreCase = true) -> "text/x-ssa"
            url.contains(".vtt", ignoreCase = true) -> "text/vtt"
            url.contains(".srt", ignoreCase = true) -> "application/x-subrip"
            else -> response.header("Content-Type") ?: "text/plain"
        }
        val length = body.contentLength()
        val inputStream = body.byteStream()

        return if (length > 0) {
            newFixedLengthResponse(Status.OK, contentType, inputStream, length)
        } else {
            newChunkedResponse(Status.OK, contentType, inputStream)
        }
    }

    private fun serveSegment(
        finalUrl: String,
        proxyHeaders: Headers,
    ): Response {
        val request = Request.Builder().url(finalUrl).headers(proxyHeaders).build()
        val response = proxyClient.newCall(request).execute()

        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            return newFixedLengthResponse(
                Status.lookup(code) ?: Status.INTERNAL_ERROR,
                "text/plain",
                "CDN Error: $code",
            )
        }

        val body = response.body
        val isKey = finalUrl.substringBefore('?').endsWith("key.bin", ignoreCase = true)
        val contentType = if (isKey) "application/octet-stream" else "video/mp2t"
        val originalLength = body.contentLength()

        // FlixWasm streams use standard AES-128 HLS segments (or key.bin) without 16-byte XOR masking.
        if (playlistKey.isNotEmpty() || playlistKeys.isNotEmpty() || segmentMask.isEmpty() || isKey) {
            val inputStream = body.byteStream()
            return if (originalLength > 0) {
                newFixedLengthResponse(Status.OK, contentType, inputStream, originalLength)
            } else {
                newChunkedResponse(Status.OK, contentType, inputStream)
            }
        }

        val source = body.source()

        val headerBytes = try {
            source.peek().readByteArray(13)
        } catch (_: java.io.EOFException) {
            ByteArray(0)
        }

        val headerSize = detectHeader(headerBytes)
        val shouldXor = headerSize > 0

        val outputLength = if (originalLength > 0 && headerSize > 0) {
            originalLength - headerSize
        } else {
            originalLength
        }

        val xorSource = FlixcloudSegmentSource(source, segmentMask, headerSize, shouldXor)
        val inputStream = xorSource.buffer().inputStream()

        return if (outputLength > 0) {
            newFixedLengthResponse(Status.OK, contentType, inputStream, outputLength)
        } else {
            newChunkedResponse(Status.OK, contentType, inputStream)
        }
    }

    private fun serveManifest(
        url: String,
        proxyHeaders: Headers,
    ): Response {
        val request = Request.Builder().url(url).headers(proxyHeaders).build()

        var response: okhttp3.Response? = null
        var attempt = 0
        while (response == null) {
            try {
                response = proxyClient.newCall(request).execute()
            } catch (e: java.net.SocketTimeoutException) {
                attempt++
                if (attempt >= 3) throw e
            }
        }

        if (!response.isSuccessful) {
            val errorBody = response.body.string()
            response.close()
            return newFixedLengthResponse(
                Status.lookup(response.code) ?: Status.INTERNAL_ERROR,
                "text/plain",
                "Manifest Error: $errorBody",
            )
        }

        val rawBody = response.body.string()
        response.close()

        val parentHttpUrl = url.toHttpUrl()
        val xorKey = playlistKeys[keyOf(parentHttpUrl)] ?: playlistKey
        val bodyText = if (xorKey.isNotEmpty()) {
            runCatching { FlixWasm.decryptPlaylist(rawBody, xorKey) }.getOrDefault(rawBody)
        } else {
            rawBody
        }

        val modifiedText = bodyText.split("\n").joinToString("\n") { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@joinToString ""

            if (trimmed.startsWith("#")) {
                val cleanedLine = if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                    val peakBw = BANDWIDTH_REGEX.find(trimmed)?.groupValues?.get(1)?.toLongOrNull()
                    val avgBw = AVERAGE_BANDWIDTH_REGEX.find(trimmed)?.groupValues?.get(1)?.toLongOrNull()

                    if (peakBw != null && peakBw < 100_000L) {
                        val finalBw = if (avgBw != null && avgBw > 100_000L) {
                            avgBw
                        } else {
                            peakBw * 1000L
                        }
                        trimmed.replace(BANDWIDTH_REGEX, "BANDWIDTH=$finalBw")
                    } else {
                        trimmed
                    }
                } else {
                    trimmed
                }

                if (cleanedLine.contains("URI=\"")) {
                    val uri = URI_REGEX.find(cleanedLine)?.groupValues?.get(1) ?: ""
                    if (uri.isNotEmpty()) {
                        var resolvedUri = parentHttpUrl.resolve(uri).toString()
                        resolvedUri = ensureToken(resolvedUri, url)
                        if (xorKey.isNotEmpty()) registerStream(resolvedUri, xorKey)
                        val newUri = createProxyUrl(resolvedUri)
                        cleanedLine.replace(URI_REGEX, "URI=\"$newUri\"")
                    } else {
                        cleanedLine
                    }
                } else {
                    cleanedLine
                }
            } else {
                var resolvedUrl = parentHttpUrl.resolve(trimmed).toString()
                resolvedUrl = ensureToken(resolvedUrl, url)
                if (resolvedUrl.contains(".m3u8") && xorKey.isNotEmpty()) {
                    registerStream(resolvedUrl, xorKey)
                }
                createProxyUrl(resolvedUrl)
            }
        }

        return newFixedLengthResponse(Status.OK, "application/vnd.apple.mpegurl", modifiedText)
    }

    private fun keyOf(url: HttpUrl): String = url.host + url.encodedPath.substringBeforeLast('/') + "/"

    companion object {
        const val FLIX_CLOUD_URL = "https://flixcloud.cc"
        private const val MAX_STREAMS = 256
        private val URI_REGEX = Regex("URI=\"(.*?)\"")
        private val BANDWIDTH_REGEX = Regex("""BANDWIDTH=(\d+)""")
        private val AVERAGE_BANDWIDTH_REGEX = Regex("""AVERAGE-BANDWIDTH=(\d+)""")

        private fun detectHeader(data: ByteArray): Int = when {
            data.size >= 12 &&
                data[0] == 0x52.toByte() && data[1] == 0x49.toByte() &&
                data[2] == 0x46.toByte() && data[3] == 0x46.toByte() &&
                data[8] == 0x57.toByte() && data[9] == 0x45.toByte() &&
                data[10] == 0x42.toByte() && data[11] == 0x50.toByte() -> 12

            data.size >= 4 &&
                data[0] == 0x89.toByte() && data[1] == 0x50.toByte() &&
                data[2] == 0x4E.toByte() && data[3] == 0x47.toByte() -> 8

            else -> 0
        }
    }
}

private class FlixcloudSegmentSource(
    upstream: Source,
    private val mask: ByteArray,
    private val skipBytes: Int,
    private val shouldXor: Boolean,
) : ForwardingSource(upstream) {

    private var bytesSkipped = 0
    private var xorIndex = 0

    override fun read(sink: Buffer, byteCount: Long): Long {
        while (bytesSkipped < skipBytes) {
            val toSkip = (skipBytes - bytesSkipped).toLong()
            val temp = Buffer()
            val skipped = super.read(temp, toSkip)
            if (skipped == -1L) return -1L
            bytesSkipped += skipped.toInt()
        }

        val temp = Buffer()
        val n = super.read(temp, byteCount)
        if (n == -1L) return -1L

        if (shouldXor) {
            val bytes = temp.readByteArray()
            for (i in bytes.indices) {
                bytes[i] = (bytes[i].toInt() xor mask[xorIndex and 15].toInt()).toByte()
                xorIndex++
            }
            sink.write(bytes)
        } else {
            sink.write(temp, n)
        }

        return n
    }
}
