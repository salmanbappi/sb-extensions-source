package eu.kanade.tachiyomi.animeextension.all.animex.hosts

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import eu.kanade.tachiyomi.animeextension.all.animex.ANIMEX_API_UA
import eu.kanade.tachiyomi.animeextension.all.animex.AnimexProxy
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object VidcloudHostResolver : HostResolver {
    override val id = "vidcloud"
    override val displayName = "Zoro (Vidcloud)"

    private const val VIDCLOUD_ORIGIN = "https://vidcloud.se"
    private val EPISODE_ID_REGEX = Regex(""""episodeId"\s*:\s*(\d+)""")
    private val STREAM_INF_REGEX = Regex("""#EXT-X-STREAM-INF:([^\n]+)\n([^\n]+)""")
    private val RESOLUTION_REGEX = Regex("""RESOLUTION=\d+x(\d+)""")
    private val URI_ATTR_REGEX = Regex("""URI="([^"]+)"""")

    @Volatile
    private var webResolver: VidcloudWebResolver? = null

    @Volatile
    private var streamProxy: VidcloudStreamProxy? = null

    private fun getWebResolver(): VidcloudWebResolver {
        webResolver?.let { return it }
        return synchronized(this) {
            webResolver ?: VidcloudWebResolver(
                context = Injekt.get<Application>(),
                baseUrl = VIDCLOUD_ORIGIN,
                userAgent = ANIMEX_API_UA,
            ).also { webResolver = it }
        }
    }

    private fun getStreamProxy(client: OkHttpClient): VidcloudStreamProxy {
        streamProxy?.let { return it }
        return synchronized(this) {
            streamProxy ?: VidcloudStreamProxy(client).also { streamProxy = it }
        }
    }

    override suspend fun getVideos(
        slug: String,
        epNum: String,
        type: String,
        subStyle: String,
        client: OkHttpClient,
        baseHeaders: Headers,
        proxy: AnimexProxy,
        json: Json,
        watchPath: String,
    ): List<Video> {
        val anilistId = extractAnilistId(slug, watchPath) ?: return emptyList()
        val lang = if (type.equals("dub", ignoreCase = true)) "dub" else "sub"
        val embedUrl = "$VIDCLOUD_ORIGIN/s-1/$anilistId/$epNum/$lang"

        val vidcloudHeaders = baseHeaders.newBuilder()
            .set("Referer", "https://animex.one/")
            .build()

        val episodeId = try {
            client.newCall(GET(embedUrl, vidcloudHeaders)).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val html = resp.body.string()
                EPISODE_ID_REGEX.find(html)?.groupValues?.get(1)?.toIntOrNull()
            }
        } catch (_: Exception) {
            null
        } ?: return emptyList()

        val sourcesJson = getWebResolver().resolve(episodeId) ?: return emptyList()
        val entries = runCatching {
            val el = json.parseToJsonElement(sourcesJson)
            if (el is JsonArray) el.mapNotNull { it as? JsonObject } else emptyList()
        }.getOrDefault(emptyList())

        if (entries.isEmpty()) return emptyList()

        val streamHeaders = baseHeaders.newBuilder()
            .set("Origin", VIDCLOUD_ORIGIN)
            .set("Referer", "$VIDCLOUD_ORIGIN/")
            .build()

        val localProxy = getStreamProxy(client)
        val videos = mutableListOf<Video>()
        val langBadge = lang.uppercase()

        for (entry in entries) {
            val srcList = (entry["source"] as? JsonArray)?.mapNotNull { it as? JsonObject }
            val singleSrc = entry["source"] as? JsonObject
            val src = if (!srcList.isNullOrEmpty()) {
                srcList.find { it["label"]?.jsonPrimitive?.contentOrNull.equals(lang, ignoreCase = true) }
                    ?: srcList.first()
            } else {
                singleSrc ?: continue
            }

            val masterUrl = src["src"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?: src["file"]?.jsonPrimitive?.contentOrNull
                ?: continue
            if (!masterUrl.startsWith("http")) continue

            val subtitles = (entry["tracks"] as? JsonArray)?.mapNotNull { item ->
                val track = item.jsonObject
                val label = track["label"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
                if (label.equals("chapter", ignoreCase = true)) return@mapNotNull null
                val file = track["vtt_url"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.isNotBlank() }
                    ?: track["url"]?.jsonPrimitive?.contentOrNull
                    ?: return@mapNotNull null
                Track(file, label)
            } ?: emptyList()

            val rawPlaylist = try {
                client.newCall(GET(masterUrl, streamHeaders)).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    resp.body.string()
                }
            } catch (_: Exception) {
                null
            } ?: continue

            val master = Em3u8.decrypt(rawPlaylist)
                ?: rawPlaylist.takeIf { it.trimStart().startsWith("#EXTM3U") }
                ?: continue

            val referer = "$VIDCLOUD_ORIGIN/"
            val audioLines = master.lines()
                .filter { it.startsWith("#EXT-X-MEDIA:TYPE=AUDIO") }
                .map { line ->
                    URI_ATTR_REGEX.replace(line) { match ->
                        val resolved = resolveUrl(masterUrl, match.groupValues[1])
                        "URI=\"${localProxy.relay(resolved, referer)}\""
                    }
                }

            val streamInfos = STREAM_INF_REGEX.findAll(master).toList()
            if (streamInfos.isEmpty()) {
                val declared = src["quality"]?.jsonPrimitive?.contentOrNull ?: "Auto"
                val miniMaster = buildString {
                    append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n")
                    audioLines.forEach { append(it).append('\n') }
                    append("#EXT-X-STREAM-INF:BANDWIDTH=0\n")
                    append(localProxy.relay(masterUrl, referer)).append('\n')
                }
                videos.add(
                    Video(
                        videoUrl = localProxy.serveText(miniMaster, "application/vnd.apple.mpegurl"),
                        videoTitle = "ZORO: $declared ($langBadge)",
                        headers = streamHeaders,
                        subtitleTracks = subtitles,
                    ),
                )
            } else {
                for (match in streamInfos) {
                    val attrs = match.groupValues[1]
                    val uri = match.groupValues[2].trim()
                    val height = RESOLUTION_REGEX.find(attrs)?.groupValues?.get(1)?.toIntOrNull()
                    val qualityLabel = if (height != null) "${height}p" else "Auto"
                    val resolvedVariant = resolveUrl(masterUrl, uri)
                    val miniMaster = buildString {
                        append("#EXTM3U\n#EXT-X-VERSION:7\n#EXT-X-INDEPENDENT-SEGMENTS\n")
                        audioLines.forEach { append(it).append('\n') }
                        append("#EXT-X-STREAM-INF:").append(attrs).append('\n')
                        append(localProxy.relay(resolvedVariant, referer)).append('\n')
                    }
                    videos.add(
                        Video(
                            videoUrl = localProxy.serveText(miniMaster, "application/vnd.apple.mpegurl"),
                            videoTitle = "ZORO: $qualityLabel ($langBadge)",
                            headers = streamHeaders,
                            subtitleTracks = subtitles,
                        ),
                    )
                }
            }
        }

        return videos
    }

    private fun extractAnilistId(slug: String, watchPath: String): Int? {
        if (watchPath.contains("-episode-")) {
            watchPath.substringBefore("-episode-").substringAfterLast("-").toIntOrNull()?.let { return it }
        }
        return slug.substringAfterLast("-").toIntOrNull()
    }

    private fun resolveUrl(base: String, target: String): String {
        if (target.startsWith("http://") || target.startsWith("https://")) return target
        return try {
            java.net.URI(base).resolve(target).toString()
        } catch (_: Exception) {
            target
        }
    }
}

private class VidcloudWebResolver(
    private val context: Context,
    private val baseUrl: String,
    private val userAgent: String,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    @Volatile
    private var webView: WebView? = null

    private val pendingRequests = ConcurrentHashMap<String, RequestState>()

    private class RequestState {
        val latch = CountDownLatch(1)
        var result: String? = null
        var error: String? = null
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun onSuccess(reqId: String, json: String) {
            pendingRequests[reqId]?.let { state ->
                state.result = json
                state.latch.countDown()
            }
        }

        @JavascriptInterface
        fun onError(reqId: String, err: String) {
            pendingRequests[reqId]?.let { state ->
                state.error = err
                state.latch.countDown()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebViewInternal() {
        if (webView != null) return
        val wv = WebView(context)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            userAgentString = userAgent
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        }
        wv.addJavascriptInterface(AndroidBridge(), "androidBridge")
        wv.webViewClient = object : WebViewClient() {
            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?,
            ): Boolean {
                destroyWebView()
                return true
            }
        }
        wv.loadDataWithBaseURL(baseUrl, HTML_SHELL, "text/html", "UTF-8", null)
        webView = wv
    }

    fun resolve(remoteId: Int, timeoutSec: Long = 25): String? {
        val initLatch = CountDownLatch(1)
        synchronized(lock) {
            if (webView == null) {
                mainHandler.post {
                    try {
                        ensureWebViewInternal()
                    } finally {
                        initLatch.countDown()
                    }
                }
                initLatch.await(5, TimeUnit.SECONDS)
            }
        }

        val reqId = UUID.randomUUID().toString()
        val state = RequestState()
        pendingRequests[reqId] = state

        mainHandler.post {
            val wv = webView
            if (wv == null) {
                state.error = "WebView unavailable"
                state.latch.countDown()
                return@post
            }
            wv.evaluateJavascript("window.resolveSources('$reqId', $remoteId);", null)
        }

        val finished = try {
            state.latch.await(timeoutSec, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            false
        }

        pendingRequests.remove(reqId)

        if (!finished) {
            destroyWebView()
            return null
        }

        if (state.error != null) return null
        return state.result
    }

    private fun destroyWebView() {
        mainHandler.post {
            try {
                webView?.stopLoading()
                webView?.destroy()
            } catch (_: Exception) {}
            webView = null
        }
    }

    companion object {
        private val HTML_SHELL = """
            <!DOCTYPE html>
            <html>
            <head>
                <script>
                    window.resolveSources = async function(reqId, id) {
                        var tries = 0;
                        while ((!window.__oct || typeof window.__oct.open !== 'function') && tries++ < 150) {
                            await new Promise(function(r) { setTimeout(r, 100); });
                        }
                        if (!window.__oct || typeof window.__oct.open !== 'function') {
                            androidBridge.onError(reqId, 'Security runtime (__oct) unavailable');
                            return;
                        }
                        try {
                            var res = await window.__oct.open(Number(id));
                            androidBridge.onSuccess(reqId, JSON.stringify(res));
                        } catch (e) {
                            androidBridge.onError(reqId, (e && e.message) ? e.message : String(e));
                        }
                    };
                </script>
                <script src="https://cdn.vidcloud.se/cjs/vendor.js"></script>
            </head>
            <body></body>
            </html>
        """.trimIndent()
    }
}

private object Em3u8 {
    private const val PREFIX = "EM3U8v1:"
    private const val IV_LENGTH = 12
    private const val TAG_LENGTH = 16

    private val KEY = byteArrayOf(
        0x6e.toByte(), 0xe2.toByte(), 0x72.toByte(), 0x13.toByte(),
        0x27.toByte(), 0xed.toByte(), 0x46.toByte(), 0x9b.toByte(),
        0xb6.toByte(), 0xd9.toByte(), 0x3a.toByte(), 0xb9.toByte(),
        0xb7.toByte(), 0xa8.toByte(), 0x38.toByte(), 0x04.toByte(),
        0x51.toByte(), 0x90.toByte(), 0xb5.toByte(), 0xba.toByte(),
        0x85.toByte(), 0xd9.toByte(), 0xce.toByte(), 0xa3.toByte(),
        0xb1.toByte(), 0xe1.toByte(), 0x78.toByte(), 0x05.toByte(),
        0xf7.toByte(), 0xb4.toByte(), 0xae.toByte(), 0xf6.toByte(),
    )

    fun decrypt(payload: String): String? {
        val trimmed = payload.trimStart().removePrefix("\uFEFF")
        if (!trimmed.startsWith(PREFIX)) return null
        return try {
            val raw = Base64.decode(trimmed.removePrefix(PREFIX).trim(), Base64.DEFAULT)
            if (raw.size < IV_LENGTH + TAG_LENGTH + 1) return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE,
                SecretKeySpec(KEY, "AES"),
                GCMParameterSpec(128, raw.copyOfRange(0, IV_LENGTH)),
            )
            String(cipher.doFinal(raw, IV_LENGTH, raw.size - IV_LENGTH), Charsets.UTF_8)
                .takeIf { it.trimStart().startsWith("#EXTM3U") }
        } catch (_: Exception) {
            null
        }
    }
}

private class VidcloudStreamProxy(private val client: OkHttpClient) {
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()

    @Volatile
    private var port: Int = 0

    private val textStore = ConcurrentHashMap<String, Pair<ByteArray, String>>()

    fun serveText(content: String, mime: String): String {
        start()
        if (textStore.size >= 128) textStore.clear()
        val id = UUID.randomUUID().toString().replace("-", "")
        textStore[id] = content.toByteArray(Charsets.UTF_8) to mime
        return "http://127.0.0.1:$port/text?id=$id"
    }

    fun relay(url: String, referer: String): String {
        start()
        return "http://127.0.0.1:$port/relay?url=${URLEncoder.encode(url, "UTF-8")}&ref=${URLEncoder.encode(referer, "UTF-8")}"
    }

    @Synchronized
    private fun start() {
        if (serverSocket != null && !serverSocket!!.isClosed) return
        val ss = ServerSocket(0, 64, InetAddress.getByName("127.0.0.1"))
        port = ss.localPort
        serverSocket = ss
        Thread({
            while (!ss.isClosed) {
                try {
                    val socket = ss.accept()
                    executor.execute { handle(socket) }
                } catch (_: Exception) {
                    if (ss.isClosed) break
                }
            }
        }, "vidcloud-proxy").apply { isDaemon = true }.start()
    }

    private fun handle(socket: Socket) {
        socket.use { s ->
            val input = s.getInputStream().bufferedReader()
            val reqLine = input.readLine() ?: return
            while (true) {
                val h = input.readLine()
                if (h.isNullOrEmpty()) break
            }
            val parts = reqLine.split(" ")
            val pathAndQuery = parts.getOrNull(1) ?: return
            val query = pathAndQuery.substringAfter("?", "")
            val params = query.split("&").mapNotNull {
                val idx = it.indexOf('=')
                if (idx <= 0) {
                    null
                } else {
                    URLDecoder.decode(it.substring(0, idx), "UTF-8") to URLDecoder.decode(it.substring(idx + 1), "UTF-8")
                }
            }.toMap()

            val out = s.getOutputStream()
            when {
                pathAndQuery.startsWith("/text") -> {
                    val entry = textStore[params["id"]]
                    if (entry == null) {
                        out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
                    } else {
                        val (bytes, mime) = entry
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        out.write(bytes)
                    }
                }

                pathAndQuery.startsWith("/relay") -> {
                    val targetUrl = params["url"] ?: run {
                        out.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\n\r\n".toByteArray())
                        return
                    }
                    val referer = params["ref"] ?: "https://vidcloud.se/"
                    val req = Request.Builder()
                        .url(targetUrl)
                        .header("User-Agent", ANIMEX_API_UA)
                        .header("Referer", referer)
                        .header("Origin", referer.trimEnd('/'))
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            out.write("HTTP/1.1 ${resp.code} Error\r\nContent-Length: 0\r\n\r\n".toByteArray())
                            return
                        }
                        val bytes = resp.body.bytes()
                        val asText = runCatching { String(bytes, Charsets.UTF_8) }.getOrNull()
                        val decrypted = asText?.let { Em3u8.decrypt(it) }
                            ?: asText?.takeIf { it.trimStart().startsWith("#EXTM3U") }
                        if (decrypted != null) {
                            val rewritten = decrypted.lines().joinToString("\n") { line ->
                                val trimmed = line.trim()
                                when {
                                    trimmed.isEmpty() -> ""

                                    trimmed.startsWith("#") -> {
                                        if (trimmed.contains("URI=\"")) {
                                            Regex("""URI="([^"]+)"""").replace(trimmed) { m ->
                                                val resolved = resolveUrl(targetUrl, m.groupValues[1])
                                                "URI=\"${relay(resolved, referer)}\""
                                            }
                                        } else {
                                            trimmed
                                        }
                                    }

                                    else -> relay(resolveUrl(targetUrl, trimmed), referer)
                                }
                            }.toByteArray(Charsets.UTF_8)
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: application/vnd.apple.mpegurl\r\nContent-Length: ${rewritten.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(rewritten)
                        } else {
                            out.write("HTTP/1.1 200 OK\r\nContent-Type: video/mp2t\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray())
                            out.write(bytes)
                        }
                    }
                }

                else -> out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray())
            }
            out.flush()
        }
    }

    private fun resolveUrl(base: String, target: String): String {
        if (target.startsWith("http://") || target.startsWith("https://")) return target
        return try {
            java.net.URI(base).resolve(target).toString()
        } catch (_: Exception) {
            target
        }
    }
}
