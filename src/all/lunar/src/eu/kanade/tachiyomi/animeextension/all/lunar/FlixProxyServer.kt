package eu.kanade.tachiyomi.animeextension.all.lunar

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
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.TimeUnit

class FlixProxyServer(
    private val headers: Headers,
    @Volatile private var playlistKey: ByteArray,
) : NanoHTTPD("127.0.0.1", 0) {

    private val streamKeys: MutableMap<String, ByteArray> = Collections.synchronizedMap(
        object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>) = size > MAX_STREAMS
        },
    )

    fun updatePlaylistKey(newKey: ByteArray) {
        if (!newKey.contentEquals(playlistKey)) {
            playlistKey = newKey
        }
    }

    fun registerStream(streamUrl: String, key: ByteArray) {
        playlistKey = key
        runCatching {
            streamKeys[keyOf(streamUrl.toHttpUrl())] = key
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

    fun createProxyUrl(originalUrl: String): String {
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
        val contentType = if (finalUrl.contains("key.bin")) {
            response.header("Content-Type") ?: "application/octet-stream"
        } else {
            "video/mp2t"
        }
        val length = body.contentLength()
        val inputStream = body.byteStream()

        return if (length > 0) {
            newFixedLengthResponse(Status.OK, contentType, inputStream, length)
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
            val code = response.code
            val errorBody = response.body.string()
            response.close()
            return newFixedLengthResponse(
                Status.lookup(code) ?: Status.INTERNAL_ERROR,
                "text/plain",
                "Manifest Error: $errorBody",
            )
        }

        val rawBody = response.body.string()
        response.close()

        val parentHttpUrl = url.toHttpUrl()
        val activeKey = streamKeys[keyOf(parentHttpUrl)] ?: playlistKey
        val bodyText = runCatching { FlixWasm.decryptPlaylist(rawBody, activeKey) }.getOrDefault(rawBody)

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
                        runCatching { streamKeys[keyOf(resolvedUri.toHttpUrl())] = activeKey }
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
                runCatching { streamKeys[keyOf(resolvedUrl.toHttpUrl())] = activeKey }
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
    }
}
