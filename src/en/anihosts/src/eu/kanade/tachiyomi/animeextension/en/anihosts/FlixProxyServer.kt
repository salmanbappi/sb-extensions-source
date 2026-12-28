package eu.kanade.tachiyomi.animeextension.en.anihosts

import okhttp3.ConnectionPool
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import okio.ForwardingSource
import okio.Source
import okio.buffer
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Dependency-free loopback HTTP relay (`java.net.ServerSocket`, no NanoHTTPD)
 * kept inside `src/en/anihosts/` to strip disguised RIFF/WEBP (12B) or PNG (8B)
 * headers and XOR-unscramble FlixCloud ("Kaze") HLS segments on the fly using
 * the live 16-byte mask scraped from `hls.js`.
 */
class FlixProxyServer(
    private val headers: Headers,
    @Volatile private var segmentMask: ByteArray,
) {
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()

    @Volatile
    private var port: Int = 0

    val isAlive: Boolean
        get() = serverSocket?.isClosed == false

    fun start() {
        if (isAlive) return
        synchronized(this) {
            if (isAlive) return
            val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
            serverSocket = socket
            port = socket.localPort
            executor.execute {
                while (!socket.isClosed) {
                    val conn = try {
                        socket.accept()
                    } catch (_: Exception) {
                        return@execute
                    }
                    executor.execute { handle(conn) }
                }
            }
        }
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

    fun createProxyUrl(originalUrl: String, wPayload: String): String {
        start()
        val params = "url=${URLEncoder.encode(originalUrl, "UTF-8")}&w_payload=${URLEncoder.encode(wPayload, "UTF-8")}"
        return "http://127.0.0.1:$port/proxy?$params"
    }

    fun createSubtitleUrl(originalUrl: String): String {
        start()
        val ext = when {
            originalUrl.contains(".ass", ignoreCase = true) -> ".ass"
            originalUrl.contains(".vtt", ignoreCase = true) -> ".vtt"
            originalUrl.contains(".srt", ignoreCase = true) -> ".srt"
            else -> ""
        }
        return "http://127.0.0.1:$port/sub$ext?url=${URLEncoder.encode(originalUrl, "UTF-8")}"
    }

    private fun wrapInDecApi(originalUrl: String, wPayload: String): String {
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

    private fun handle(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.setSoLinger(true, 5)
            val reader = socket.getInputStream().bufferedReader()
            val requestLine = reader.readLine() ?: return
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
            }

            val parts = requestLine.split(" ")
            val isHead = parts.firstOrNull().equals("HEAD", ignoreCase = true)
            val rawPath = parts.getOrNull(1) ?: return
            val uri = rawPath.substringBefore("?")
            val params = rawPath.substringAfter("?", "")
                .split("&")
                .mapNotNull { pair ->
                    val sep = pair.indexOf('=')
                    if (sep <= 0) {
                        null
                    } else {
                        val k = URLDecoder.decode(pair.take(sep), "UTF-8")
                        val v = URLDecoder.decode(pair.drop(sep + 1), "UTF-8")
                        k to v
                    }
                }
                .toMap()

            val url = params["url"] ?: return sendText(socket, 400, "Bad Request", "Missing url", isHead)
            val wPayload = params["w_payload"] ?: ""

            val isSubtitle = uri.startsWith("/sub") ||
                url.contains(".ass", ignoreCase = true) ||
                url.contains(".srt", ignoreCase = true) ||
                url.contains(".vtt", ignoreCase = true)
            if (isSubtitle) {
                serveSubtitle(socket, url, isHead)
                return
            }

            val isManifest = url.contains(".m3u8")
            val finalUrl = if (isManifest) wrapInDecApi(url, wPayload) else url
            val proxyHeaders = headers.newBuilder()
                .set("Accept", "*/*")
                .removeAll("Origin").removeAll("Referer")
                .removeAll("Sec-Fetch-Dest").removeAll("Sec-Fetch-Mode")
                .removeAll("Sec-Fetch-Site").removeAll("Accept-Encoding")
                .apply {
                    if (finalUrl.contains(ENC_DEC_URL)) {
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

            if (!isManifest) {
                serveSegment(socket, finalUrl, proxyHeaders, isHead)
            } else {
                serveManifest(socket, url, finalUrl, wPayload, proxyHeaders, isHead)
            }
        } catch (e: Exception) {
            runCatching {
                val code = if (e is java.net.SocketTimeoutException) 503 else 500
                sendText(socket, code, "Error", e.toString(), false)
            }
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun serveSubtitle(socket: Socket, url: String, isHead: Boolean) {
        val proxyHeaders = headers.newBuilder()
            .set("Accept", "*/*")
            .removeAll("Origin").removeAll("Referer")
            .removeAll("Sec-Fetch-Dest").removeAll("Sec-Fetch-Mode")
            .removeAll("Sec-Fetch-Site").removeAll("Accept-Encoding")
            .add("Origin", FLIX_CLOUD_URL)
            .add("Referer", "$FLIX_CLOUD_URL/")
            .build()

        proxyClient.newCall(Request.Builder().url(url).headers(proxyHeaders).build()).execute().use { response ->
            if (!response.isSuccessful) {
                sendText(socket, response.code, "Error", "Subtitle CDN Error: ${response.code}", isHead)
                return
            }
            val contentType = when {
                url.contains(".ass", ignoreCase = true) -> "text/x-ssa"
                url.contains(".vtt", ignoreCase = true) -> "text/vtt"
                url.contains(".srt", ignoreCase = true) -> "application/x-subrip"
                else -> response.header("Content-Type") ?: "text/plain"
            }
            val bytes = if (isHead) ByteArray(0) else response.body.bytes()
            val len = if (isHead) response.body.contentLength().coerceAtLeast(0L) else bytes.size.toLong()
            val out = socket.getOutputStream()
            writeHeaders(out, 200, "OK", contentType, len)
            if (!isHead) out.write(bytes)
            out.flush()
        }
    }

    private fun serveSegment(socket: Socket, finalUrl: String, proxyHeaders: Headers, isHead: Boolean) {
        proxyClient.newCall(Request.Builder().url(finalUrl).headers(proxyHeaders).build()).execute().use { response ->
            if (!response.isSuccessful) {
                sendText(socket, response.code, "Error", "CDN Error: ${response.code}", isHead)
                return
            }
            val body = response.body
            val source = body.source()
            val headerBytes = try {
                source.peek().readByteArray(13)
            } catch (_: java.io.EOFException) {
                ByteArray(0)
            }
            val headerSize = detectHeader(headerBytes)
            val shouldXor = headerSize > 0
            val origLen = body.contentLength()
            val outLen = if (origLen > 0 && headerSize > 0) origLen - headerSize else origLen

            val out = socket.getOutputStream()
            writeHeaders(out, 200, "OK", "video/mp2t", outLen)
            if (!isHead) {
                val xorSource = FlixcloudSegmentSource(source, segmentMask, headerSize, shouldXor)
                xorSource.buffer().inputStream().use { input ->
                    input.copyTo(out)
                }
            }
            out.flush()
        }
    }

    private fun serveManifest(
        socket: Socket,
        url: String,
        finalUrl: String,
        wPayload: String,
        proxyHeaders: Headers,
        isHead: Boolean,
    ) {
        val request = Request.Builder().url(finalUrl).headers(proxyHeaders).build()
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

        response.use { resp ->
            if (!resp.isSuccessful) {
                sendText(socket, resp.code, "Error", "Manifest Error: ${resp.body.string()}", isHead)
                return
            }
            val bodyText = resp.body.string()
            val parentHttpUrl = if (url.contains(ENC_DEC_URL)) {
                url.toHttpUrl().queryParameter("url")?.toHttpUrl() ?: url.toHttpUrl()
            } else {
                url.toHttpUrl()
            }

            val modifiedText = bodyText.split("\n").joinToString("\n") { line ->
                val trimmed = line.trim()
                if (trimmed.isEmpty()) return@joinToString ""

                if (trimmed.startsWith("#")) {
                    val cleanedLine = if (trimmed.startsWith("#EXT-X-STREAM-INF")) {
                        val peakBw = BANDWIDTH_REGEX.find(trimmed)?.groupValues?.get(1)?.toLongOrNull()
                        val avgBw = AVERAGE_BANDWIDTH_REGEX.find(trimmed)?.groupValues?.get(1)?.toLongOrNull()
                        if (peakBw != null && peakBw < 100_000L) {
                            val finalBw = if (avgBw != null && avgBw > 100_000L) avgBw else peakBw * 1000L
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
                            cleanedLine.replace(URI_REGEX, "URI=\"${createProxyUrl(resolvedUri, wPayload)}\"")
                        } else {
                            cleanedLine
                        }
                    } else {
                        cleanedLine
                    }
                } else {
                    var resolvedUrl = parentHttpUrl.resolve(trimmed).toString()
                    resolvedUrl = ensureToken(resolvedUrl, url)
                    createProxyUrl(resolvedUrl, wPayload)
                }
            }

            val bytes = modifiedText.toByteArray(Charsets.UTF_8)
            val out = socket.getOutputStream()
            writeHeaders(out, 200, "OK", "application/vnd.apple.mpegurl", bytes.size.toLong())
            if (!isHead) out.write(bytes)
            out.flush()
        }
    }

    private fun sendText(socket: Socket, code: Int, reason: String, body: String, isHead: Boolean) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val out = socket.getOutputStream()
        writeHeaders(out, code, reason, "text/plain; charset=utf-8", bytes.size.toLong())
        if (!isHead) out.write(bytes)
        out.flush()
    }

    private fun writeHeaders(out: OutputStream, code: Int, reason: String, contentType: String, contentLength: Long) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Connection: close\r\n")
        if (contentLength >= 0L) {
            sb.append("Content-Length: ").append(contentLength).append("\r\n")
        }
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.US_ASCII))
    }

    companion object {
        const val FLIX_CLOUD_URL = "https://flixcloud.cc"
        const val ENC_DEC_URL = "https://enc-dec.app"
        const val DEC_API = "$ENC_DEC_URL/api"

        private val URI_REGEX = Regex("""URI="(.*?)"""")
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
