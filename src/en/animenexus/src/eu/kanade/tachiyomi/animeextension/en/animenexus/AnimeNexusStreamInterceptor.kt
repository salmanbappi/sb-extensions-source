package eu.kanade.tachiyomi.animeextension.en.animenexus

import android.util.Log
import keiyoushi.source.stream.StreamInterceptor
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.ConnectionPool
import okhttp3.CookieJar
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * In-process [StreamInterceptor] for `anime.nexus` HLS streams.
 *
 * Uses `AniSource`'s built-in [keiyoushi.source.stream.StreamProxy] (no standalone loopback server)
 * to authenticate with `prd-socket.anime.nexus/video` over Socket.IO v4, fetch short-lived tokens
 * for the master playlist, variant manifests, init segments, and `.m4s` media segments, and attach
 * the required `X-Challenge` / `X-Encrypted-Secret` / `X-Video-UUID` / `X-Session-ID` headers.
 */
internal class AnimeNexusStreamInterceptor(
    private val baseUrl: String,
    private val json: Json,
    private val cookieJar: CookieJar,
    private val baseHeaders: () -> Headers,
    private val prefetchPercent: () -> Int = { 10 },
) : StreamInterceptor {

    private val upstreamClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .cookieJar(cookieJar)
            .protocols(listOf(Protocol.HTTP_1_1))
            .connectionPool(ConnectionPool(20, 2, TimeUnit.MINUTES))
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val wsClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .cookieJar(CookieJar.NO_COOKIES)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val prefetchExecutor = Executors.newSingleThreadExecutor { r ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            r.run()
        }, "anx-prefetch").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    private val pairPlaylists = ConcurrentHashMap<String, String>()

    private val sessions = ConcurrentHashMap<String, SocketSession>()

    @Volatile
    private var activeVideoId: String? = null

    fun ensureSession(
        videoId: String,
        hlsUrl: String,
        watchUrl: String,
        userAgent: String?,
        turnstileToken: String? = null,
        fingerprint: String? = null,
        attestationJson: String? = null,
    ): Boolean {
        activeVideoId = videoId
        val existing = sessions[videoId]
        if (existing != null && existing.isReady()) {
            return true
        }

        val fp = fingerprint?.takeIf { it.isNotBlank() }
            ?: existing?.fingerprint
            ?: generateFingerprint()

        var refId: String? = null
        var proofSecret: String? = null

        if (!attestationJson.isNullOrBlank()) {
            val obj = runCatching { json.parseToJsonElement(attestationJson).jsonObject }.getOrNull()
            refId = obj?.get("refId")?.jsonPrimitive?.content
                ?: obj?.get("ref")?.jsonPrimitive?.content
            proofSecret = obj?.get("wireSecret")?.jsonPrimitive?.content
                ?: obj?.get("proofKey")?.jsonPrimitive?.content
                ?: obj?.get("wireProofKey")?.jsonPrimitive?.content
                ?: obj?.get("secret")?.jsonPrimitive?.content
                ?: obj?.get("key")?.jsonPrimitive?.content
        }

        if (refId.isNullOrBlank()) {
            val wsTokenBody = buildString {
                append("""{"videoId":""")
                append(quoteJson(videoId))
                append(""","fingerprint":""")
                append(quoteJson(fp))
                append(""","purpose":"init"""")
                if (!turnstileToken.isNullOrBlank()) {
                    append(""","turnstileToken":""")
                    append(quoteJson(turnstileToken))
                }
                append('}')
            }

            val req = Request.Builder()
                .url("$baseUrl/api/auth/ws-token")
                .headers(
                    baseHeaders().newBuilder()
                        .set("Origin", baseUrl)
                        .set("Referer", watchUrl)
                        .set("Content-Type", "application/json")
                        .build(),
                )
                .post(wsTokenBody.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            val attOk = upstreamClient.newCall(req).execute().use { res ->
                val rawBody = res.body.string()
                if (!res.isSuccessful) {
                    Log.w(TAG, "ws-token failed HTTP ${res.code}: ${rawBody.take(300)}")
                    return@use false
                }
                val obj = runCatching { json.parseToJsonElement(rawBody).jsonObject }.getOrNull()
                    ?: return@use false
                refId = obj["refId"]?.jsonPrimitive?.content
                    ?: obj["ref"]?.jsonPrimitive?.content
                proofSecret = obj["wireSecret"]?.jsonPrimitive?.content
                    ?: obj["proofKey"]?.jsonPrimitive?.content
                    ?: obj["wireProofKey"]?.jsonPrimitive?.content
                    ?: obj["secret"]?.jsonPrimitive?.content
                    ?: obj["key"]?.jsonPrimitive?.content
                if (refId.isNullOrBlank()) {
                    Log.w(TAG, "ws-token missing refId: ${rawBody.take(300)}")
                    return@use false
                }
                true
            }

            if (!attOk) return false
        }

        existing?.close()
        val socketCookieHeader = buildSocketCookieHeader(baseUrl)
        val session = SocketSession(
            client = wsClient,
            json = json,
            origin = baseUrl,
            userAgent = userAgent,
            cookieHeader = socketCookieHeader,
            videoId = videoId,
            m3u8Url = hlsUrl,
            fingerprint = fp,
            refId = refId,
            proofSecret = proofSecret,
        )
        if (!session.connectAndAuth()) {
            session.close()
            return false
        }
        sessions[videoId] = session
        return true
    }

    fun clearSession(videoId: String) {
        sessions.remove(videoId)?.close()
    }

    /**
     * Fetches the authenticated master HLS playlist text so [AnimeNexus] can expand
     * every `(audioTrack × quality)` entry cleanly in the Qualities sheet.
     */
    fun fetchMasterPlaylist(hlsUrl: String): String? {
        val session = activeVideoId?.let { sessions[it] }
            ?: sessions.values.firstOrNull { it.isReady() }
            ?: return null
        val req = Request.Builder().url(hlsUrl).build()
        val signedReq = buildMasterRequest(req, session)
        return runCatching {
            upstreamClient.newCall(signedReq).execute().use { res ->
                if (!res.isSuccessful) {
                    Log.w(TAG, "fetchMasterPlaylist HTTP ${res.code}")
                    null
                } else {
                    val body = res.body.string()
                    val streamInfo = body.lineSequence().filter { it.startsWith("#EXT-X-STREAM-INF") }.joinToString(" | ")
                    Log.d(TAG, "masterPlaylist head: ${body.take(800)}")
                    if (streamInfo.isNotEmpty()) Log.d(TAG, "masterPlaylist streams: $streamInfo")
                    body
                }
            }
        }.onFailure { e ->
            Log.w(TAG, "fetchMasterPlaylist failed: ${e.message}")
        }.getOrNull()
    }

    /**
     * Registers a synthetic 1-video + 1-audio HLS master playlist so MPV uses a single native
     * HLS demuxer (shared PTS clock, no `audio-add` A/V drift) while keeping every
     * `(audio × quality)` entry selectable in the Qualities sheet.
     */
    fun registerPair(
        key: String,
        audioLabel: String,
        audioUrl: String,
        videoUrl: String,
        resolution: String?,
        bandwidth: Long,
    ): String {
        val safeKey = key.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        val m3u8 = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:6")
            appendLine("""#EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="$audioLabel",DEFAULT=YES,CHANNELS="2",AUTOSELECT=YES,URI="$audioUrl",CODECS="opus"""")
            append("#EXT-X-STREAM-INF:BANDWIDTH=${bandwidth.coerceAtLeast(100_000L)}")
            if (!resolution.isNullOrBlank()) append(",RESOLUTION=$resolution")
            appendLine(""",AUDIO="aud"""")
            appendLine(videoUrl)
        }
        pairPlaylists[safeKey] = m3u8
        return "https://api.anime.nexus/anx-pair/$safeKey.m3u8"
    }

    override fun handles(url: HttpUrl): Boolean {
        val host = url.host
        val path = url.encodedPath
        if (host == "api.anime.nexus" && path.startsWith("/anx-pair/") && path.endsWith(".m3u8")) {
            return true
        }
        if (host == "api.anime.nexus" && path.contains("/api/anime/video/") && path.endsWith("/stream/video.m3u8")) {
            return true
        }
        return host.endsWith(".cdn.nexus") && path.contains("/anime/streams/")
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url
        val path = url.encodedPath
        val startMs = System.currentTimeMillis()

        if (url.host == "api.anime.nexus" && path.startsWith("/anx-pair/") && path.endsWith(".m3u8")) {
            val key = path.removePrefix("/anx-pair/").removeSuffix(".m3u8")
            val m3u8 = pairPlaylists[key]
                ?: return errorResponse(request, 404, "Stream pair not found")
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "application/vnd.apple.mpegurl")
                .body(m3u8.toResponseBody("application/vnd.apple.mpegurl".toMediaType()))
                .build()
        }

        val isMaster = url.host == "api.anime.nexus" && path.endsWith("/stream/video.m3u8")
        // Always look up the session registered with the episode ID (activeVideoId).
        val session = activeVideoId?.let { sessions[it] }
            ?: sessions.values.firstOrNull { it.isReady() }
        if (session == null || !session.isReady()) {
            return errorResponse(request, 403, "AnimeNexus stream session not authenticated")
        }

        return try {
            if (isMaster) {
                upstreamClient.newCall(buildMasterRequest(request, session)).execute()
            } else {
                val segMatch = SEGMENT_REGEX.find(path)
                if (segMatch != null) {
                    val variant = segMatch.groupValues[1]
                    val segIdx = segMatch.groupValues[2].toIntOrNull() ?: 0
                    val track = segMatch.groupValues[3].toIntOrNull() ?: 0
                    session.markActiveTrack(track)
                    val (signedReq, tokenMs, cached) = buildSegmentRequest(request, session, variant, segIdx, track)
                    val cdnStartMs = System.currentTimeMillis()
                    var res = upstreamClient.newCall(signedReq).execute()
                    var retried = false
                    if (res.code == 403) {
                        res.close()
                        session.invalidateSegmentToken(variant, segIdx, track)
                        retried = true
                        Log.w(TAG, "CDN 403 for segment $path, retrying with fresh token")
                        val (retryReq, _, _) = buildSegmentRequest(request, session, variant, segIdx, track, forceRefresh = true)
                        res = upstreamClient.newCall(retryReq).execute()
                    }
                    val cdnMs = System.currentTimeMillis() - cdnStartMs
                    val totalMs = System.currentTimeMillis() - startMs
                    if (totalMs > 400 || retried || !res.isSuccessful || segIdx <= 5) {
                        Log.d(
                            TAG,
                            "seg v=$variant i=$segIdx t=$track code=${res.code} tok=${tokenMs}ms(${if (cached) "hit" else "miss"}) cdn=${cdnMs}ms tot=${totalMs}ms len=${res.body.contentLength()}",
                        )
                    }
                    res
                } else {
                    val tokStart = System.currentTimeMillis()
                    val manifestReq = buildManifestRequest(request, session)
                    val tokMs = System.currentTimeMillis() - tokStart
                    val cdnStart = System.currentTimeMillis()
                    var res = upstreamClient.newCall(manifestReq).execute()
                    if (res.code == 403) {
                        res.close()
                        Log.w(TAG, "CDN 403 for manifest $path, retrying with fresh token")
                        res = upstreamClient.newCall(buildManifestRequest(request, session)).execute()
                    }
                    Log.d(TAG, "man ${path.substringAfterLast('/')} code=${res.code} tok=${tokMs}ms cdn=${System.currentTimeMillis() - cdnStart}ms")
                    res
                }
            }
        } catch (e: SocketTimeoutException) {
            errorResponse(request, 503, e.message ?: "Stream token timeout")
        } catch (e: Exception) {
            Log.e(TAG, "Stream proxy failed for $url", e)
            errorResponse(request, 502, e.message ?: "Stream proxy error")
        }
    }

    private fun buildMasterRequest(request: Request, session: SocketSession): Request {
        val token = session.requestMasterToken()
            ?: throw IOException("Failed to acquire master manifest token")
        val signedUrl = request.url.newBuilder()
            .setQueryParameter("token", token)
            .setQueryParameter("requestType", "master")
            .setQueryParameter("sessionId", session.sessionId)
            .build()

        val headers = baseHeaders().newBuilder()
            .set("Accept", "*/*")
            .set("Origin", baseUrl)
            .set("Referer", "$baseUrl/")
            .set("X-Challenge", session.challenge)
            .set("X-Encrypted-Secret", session.encryptedSecret)
            .set("X-Session-ID", session.sessionId)
            .set("X-Fingerprint", session.fingerprint)
            .build()

        return request.newBuilder().url(signedUrl).headers(headers).build()
    }

    private fun buildManifestRequest(request: Request, session: SocketSession): Request {
        val pathname = request.url.encodedPath
        val token = session.requestManifestToken(pathname)
            ?: throw IOException("Failed to acquire variant manifest token")
        val signedUrl = request.url.newBuilder()
            .setQueryParameter("token", token)
            .setQueryParameter("requestType", "manifest")
            .setQueryParameter("sessionId", session.sessionId)
            .build()

        val headers = commonCdnHeaders(session)
        return request.newBuilder().url(signedUrl).headers(headers).build()
    }

    private fun buildSegmentRequest(
        request: Request,
        session: SocketSession,
        variant: String,
        segIdx: Int,
        track: Int,
        forceRefresh: Boolean = false,
    ): Triple<Request, Long, Boolean> {
        val pathname = request.url.encodedPath
        val wasCached = !forceRefresh && session.hasCachedSegmentToken(variant, segIdx, track)
        val tokStart = System.currentTimeMillis()
        val token = session.requestSegmentToken(variant, segIdx, track, pathname, forceRefresh = forceRefresh)
            ?: throw IOException("Failed to acquire segment token")
        val tokenMs = System.currentTimeMillis() - tokStart

        // Prefetch upcoming segment tokens in the background so MPV doesn't stall on Socket.IO.
        val pct = prefetchPercent().coerceIn(0, 100)
        if (pct > 0) {
            val lookAhead = ((pct / 10) * 2).coerceIn(2, 20)
            scheduleSegmentPrefetch(session, variant, segIdx, track, pathname, lookAhead)
        }

        val signedUrl = request.url.newBuilder()
            .setQueryParameter("token", token)
            .setQueryParameter("requestType", "segment")
            .setQueryParameter("sessionId", session.sessionId)
            .setQueryParameter("segmentPath", pathname)
            .build()

        val headers = commonCdnHeaders(session)
        return Triple(request.newBuilder().url(signedUrl).headers(headers).build(), tokenMs, wasCached)
    }

    private fun scheduleSegmentPrefetch(
        session: SocketSession,
        variant: String,
        currentIdx: Int,
        track: Int,
        samplePathname: String,
        lookAhead: Int,
    ) {
        val idxStr = String.format("%04d", currentIdx)
        val suffix = "_${variant}_$idxStr-$track.m4s"
        if (!samplePathname.endsWith(suffix)) return
        val prefix = samplePathname.removeSuffix(suffix)

        for (offset in 1..lookAhead) {
            val nextIdx = currentIdx + offset
            if (!session.tryReservePrefetch(variant, nextIdx, track)) continue
            val nextPath = "${prefix}_${variant}_${String.format("%04d", nextIdx)}-$track.m4s"
            prefetchExecutor.execute {
                try {
                    session.requestSegmentToken(variant, nextIdx, track, nextPath, reserved = true)
                } finally {
                    session.releasePrefetchReservation(variant, nextIdx, track)
                }
            }
        }
    }

    private fun commonCdnHeaders(session: SocketSession): Headers = baseHeaders().newBuilder()
        .set("Accept", "*/*")
        .set("Origin", baseUrl)
        .set("Referer", "$baseUrl/")
        .set("X-Video-UUID", session.videoId)
        .set("X-Client-Fingerprint", session.fingerprint)
        .set("X-Fingerprint", session.fingerprint)
        .set("X-Session-ID", session.sessionId)
        .build()

    private fun errorResponse(request: Request, code: Int, message: String): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(message)
        .body(message.toResponseBody(TEXT_MEDIA_TYPE))
        .build()

    private fun buildSocketCookieHeader(baseUrl: String): String {
        val cm = android.webkit.CookieManager.getInstance()
        val host = baseUrl.toHttpUrl().host
        val byName = LinkedHashMap<String, String>()
        listOf("https://prd-socket.$host/", "https://$host/").forEach { url ->
            cm.getCookie(url)
                ?.split(';')
                ?.map { it.trim() }
                ?.filter { '=' in it }
                ?.forEach { pair ->
                    val name = pair.substringBefore('=').trim()
                    if (name in SOCKET_COOKIE_NAMES) byName[name] = pair
                }
        }
        val header = byName.values.joinToString("; ")
        Log.d(TAG, "Socket Cookie header: ${header.length} bytes, names=${byName.keys}")
        return header
    }

    private fun generateFingerprint(): String = "fp_${UUID.randomUUID().toString().replace("-", "")}"

    companion object {
        private const val TAG = "AnimeNexusStream"
        private const val SOCKET_BASE = "https://prd-socket.anime.nexus/api/socket/"
        private val SOCKET_COOKIE_NAMES = setOf("cf_clearance", "anime_nexus_session", "application_viewable", "sid", "nx-anonymous-viewer")
        private val JSON_MEDIA_TYPE = "application/json".toMediaType()
        private val TEXT_MEDIA_TYPE = "text/plain".toMediaType()
        private val VIDEO_ID_REGEX = Regex("""/api/anime/video/([^/]+)/stream/""")
        private val SEGMENT_REGEX = Regex("""_(\d+)_(\d+)-(\d+)\.m4s$""")

        private fun quoteJson(value: String): String = buildString {
            append('"')
            value.forEach { ch ->
                when (ch) {
                    '\\' -> append("\\\\")
                    '"' -> append("\\\"")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
            append('"')
        }

        private fun hmacSha256Hex(key: String, message: String): String {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
            return mac.doFinal(message.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
        }
    }

    private class SocketSession(
        private val client: OkHttpClient,
        private val json: Json,
        private val origin: String,
        private val userAgent: String?,
        private val cookieHeader: String,
        val videoId: String,
        private val m3u8Url: String,
        val fingerprint: String,
        private val refId: String?,
        private val proofSecret: String?,
    ) {
        private data class CachedToken(val token: String, val expiresAtMs: Long)

        private val segmentTokenCache = ConcurrentHashMap<String, CachedToken>()
        private val inFlightSegmentTokens = ConcurrentHashMap.newKeySet<String>()
        private val activeTracks = ConcurrentHashMap.newKeySet<Int>()
        private val ackCounter = AtomicInteger(1)
        private val pendingAcks = ConcurrentHashMap<Int, CountDownLatch>()
        private val ackResults = ConcurrentHashMap<Int, String>()
        private val readyLatch = CountDownLatch(2) // connected + authenticated

        @Volatile
        private var ws: WebSocket? = null

        @Volatile
        private var connected = false

        @Volatile
        private var authFailed = false

        @Volatile
        var sessionId: String = ""
            private set

        @Volatile
        var challenge: String = ""
            private set

        @Volatile
        var encryptedSecret: String = ""
            private set

        @Volatile
        private var lastMasterToken: String? = null

        fun isReady(): Boolean = connected && !authFailed && sessionId.isNotBlank() && challenge.isNotBlank() && encryptedSecret.isNotBlank()

        fun connectAndAuth(): Boolean {
            val wsUrl = SOCKET_BASE.toHttpUrl().newBuilder()
                .addQueryParameter("videoId", videoId)
                .addQueryParameter("fingerprint", fingerprint)
                .addQueryParameter("m3u8Url", m3u8Url)
                .addQueryParameter("EIO", "4")
                .addQueryParameter("transport", "websocket")
                .build()

            val req = Request.Builder()
                .url(wsUrl)
                .header("Origin", origin)
                .header("Sec-Fetch-Site", "same-site")
                .header("Sec-Fetch-Mode", "websocket")
                .header("Sec-Fetch-Dest", "empty")
                .header("Accept-Language", "en-US,en;q=0.9")
                .apply {
                    if (!userAgent.isNullOrBlank()) header("User-Agent", userAgent)
                    if (cookieHeader.isNotBlank()) header("Cookie", cookieHeader)
                }
                .build()

            ws = client.newWebSocket(
                req,
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        Log.d(TAG, "ws open HTTP ${response.code}")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        if (!text.startsWith("43/video,") && text != "2") {
                            Log.d(TAG, "ws<< ${text.take(300)}")
                        }
                        handleMessage(webSocket, text)
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        Log.d(TAG, "ws closed code=$code reason=$reason")
                        connected = false
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        val server = response?.header("server")
                        val cfMit = response?.header("cf-mitigated")
                        val body = runCatching { response?.body?.string()?.take(200) }.getOrNull()
                        Log.w(TAG, "Socket failure: ${t.message} (HTTP ${response?.code}, server=$server, cf=$cfMit, body=$body)")
                        connected = false
                        authFailed = true
                        readyLatch.countDown()
                        readyLatch.countDown()
                        pendingAcks.values.forEach { it.countDown() }
                    }
                },
            )

            readyLatch.await(12, TimeUnit.SECONDS)
            return isReady()
        }

        private fun handleMessage(webSocket: WebSocket, text: String) {
            when {
                text == "2" -> webSocket.send("3")

                text.startsWith("0{") -> webSocket.send("40/video,")

                text.startsWith("40/video,") -> {
                    connected = true
                    val nowMs = System.currentTimeMillis()
                    val authJson = buildString {
                        append("""["auth",{"fingerprint":""")
                        append(quoteJson(fingerprint))
                        if (!refId.isNullOrBlank()) {
                            append(""","ref":""")
                            append(quoteJson(refId))
                            if (!proofSecret.isNullOrBlank()) {
                                val proof = hmacSha256Hex(proofSecret, refId)
                                append(""","proof":""")
                                append(quoteJson(proof))
                            }
                        }
                        append(""","_m":{"navigation":{"startTime":0,"domContentLoaded":420,"loadComplete":980},"audio":{"sampleRate":48000,"baseLatency":0.01,"outputLatency":0.02},"screen":{"width":393,"height":873,"colorDepth":24,"pixelRatio":2.75},"collectedAt":""")
                        append(nowMs)
                        append("}}]")
                    }
                    Log.d(TAG, "ws>> auth (hasRef=${!refId.isNullOrBlank()}, hasSecret=${!proofSecret.isNullOrBlank()}, videoId=$videoId)")
                    webSocket.send("42/video,$authJson")
                }

                text.startsWith("42/video,") -> {
                    val payload = text.removePrefix("42/video,")
                    when {
                        payload.startsWith("""["connected",""") -> {
                            extractJsonObject(payload)?.let { obj ->
                                sessionId = obj["sessionId"]?.jsonPrimitive?.content.orEmpty()
                            }
                            readyLatch.countDown()
                        }

                        payload.startsWith("""["authenticated",""") -> {
                            extractJsonObject(payload)?.let { obj ->
                                challenge = obj["challenge"]?.jsonPrimitive?.content.orEmpty()
                                encryptedSecret = obj["encryptedSecret"]?.jsonPrimitive?.content.orEmpty()
                            }
                            readyLatch.countDown()
                        }

                        payload.startsWith("""["authentication-error",""") -> {
                            Log.w(TAG, "Socket authentication error: $payload")
                            authFailed = true
                            readyLatch.countDown()
                            readyLatch.countDown()
                        }
                    }
                }

                text.startsWith("43/video,") -> {
                    val rest = text.removePrefix("43/video,")
                    val bracketIdx = rest.indexOf('[')
                    if (bracketIdx > 0) {
                        val ackId = rest.substring(0, bracketIdx).toIntOrNull() ?: return
                        ackResults[ackId] = rest.substring(bracketIdx)
                        pendingAcks.remove(ackId)?.countDown()
                    }
                }
            }
        }

        private fun extractJsonObject(arrayStr: String): kotlinx.serialization.json.JsonObject? = runCatching {
            val start = arrayStr.indexOf('{')
            val end = arrayStr.lastIndexOf('}')
            if (start == -1 || end <= start) return null
            json.parseToJsonElement(arrayStr.substring(start, end + 1)).jsonObject
        }.getOrNull()

        fun requestMasterToken(): String? {
            val body = buildString {
                append("""{"requestType":"manifest"""")
                lastMasterToken?.takeIf { it.isNotBlank() }?.let { prev ->
                    append(""","prevToken":""")
                    append(quoteJson(prev))
                }
                append('}')
            }
            return emitGetToken(body)?.also { lastMasterToken = it }
        }

        fun requestManifestToken(manifestPath: String): String? {
            val body = """{"requestType":"manifest","manifestUrl":${quoteJson(manifestPath)},"videoId":${quoteJson(videoId)}}"""
            return emitGetToken(body)
        }

        fun invalidateSegmentToken(variant: String, segIdx: Int, track: Int) {
            segmentTokenCache.remove("${variant}_${segIdx}_$track")
        }

        fun markActiveTrack(track: Int) {
            activeTracks.add(track)
        }

        fun hasCachedSegmentToken(variant: String, segIdx: Int, track: Int): Boolean {
            val cached = segmentTokenCache["${variant}_${segIdx}_$track"] ?: return false
            return System.currentTimeMillis() < cached.expiresAtMs
        }

        fun tryReservePrefetch(variant: String, segIdx: Int, track: Int): Boolean {
            val key = "${variant}_${segIdx}_$track"
            val cached = segmentTokenCache[key]
            if (cached != null && System.currentTimeMillis() < cached.expiresAtMs) return false
            return inFlightSegmentTokens.add(key)
        }

        fun releasePrefetchReservation(variant: String, segIdx: Int, track: Int) {
            inFlightSegmentTokens.remove("${variant}_${segIdx}_$track")
        }

        fun requestSegmentToken(
            variant: String,
            segIdx: Int,
            track: Int,
            segmentPath: String,
            forceRefresh: Boolean = false,
            reserved: Boolean = false,
        ): String? {
            val key = "${variant}_${segIdx}_$track"
            if (!forceRefresh) {
                segmentTokenCache[key]?.let { cached ->
                    if (System.currentTimeMillis() < cached.expiresAtMs) {
                        return cached.token
                    }
                    segmentTokenCache.remove(key)
                }
            } else {
                segmentTokenCache.remove(key)
            }
            val ownsReservation = reserved || inFlightSegmentTokens.add(key)
            if (!ownsReservation) {
                // Brief wait if a prefetch thread is already requesting this exact token.
                repeat(20) {
                    Thread.sleep(50)
                    segmentTokenCache[key]?.let { cached ->
                        if (System.currentTimeMillis() < cached.expiresAtMs) return cached.token
                    }
                }
            }
            return try {
                val body = """{"requestType":"segment","variant":${quoteJson(variant)},"segIdx":$segIdx,"track":$track,"videoId":${quoteJson(videoId)},"segmentUrl":${quoteJson(segmentPath)}}"""
                emitGetToken(body)?.also { token ->
                    // Extract unix expiry from `<ts>_<hash>` prefix when available (5s safety margin).
                    val expSec = token.substringBefore('_').toLongOrNull()
                    val expiresAtMs = if (expSec != null && expSec > 1_000_000_000L) {
                        (expSec - 5L) * 1000L
                    } else {
                        System.currentTimeMillis() + 30_000L
                    }
                    segmentTokenCache[key] = CachedToken(token, expiresAtMs)
                }
            } finally {
                if (ownsReservation && !reserved) {
                    inFlightSegmentTokens.remove(key)
                }
            }
        }

        private fun emitGetToken(payloadJson: String): String? {
            val socket = ws ?: return null
            if (!connected) return null
            val ackId = ackCounter.getAndIncrement()
            val latch = CountDownLatch(1)
            pendingAcks[ackId] = latch
            val sent = socket.send("""42/video,$ackId["getToken",$payloadJson]""")
            if (!sent) {
                pendingAcks.remove(ackId)
                return null
            }
            latch.await(10, TimeUnit.SECONDS)
            pendingAcks.remove(ackId)
            val raw = ackResults.remove(ackId) ?: return null
            val obj = extractJsonObject(raw) ?: return null
            obj["error"]?.jsonPrimitive?.content?.let { err ->
                Log.w(TAG, "getToken error: $err")
                return null
            }
            return obj["token"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
        }

        fun close() {
            connected = false
            runCatching { ws?.close(1000, "done") }
            ws = null
            pendingAcks.values.forEach { it.countDown() }
            pendingAcks.clear()
            ackResults.clear()
            segmentTokenCache.clear()
            inFlightSegmentTokens.clear()
            activeTracks.clear()
        }
    }
}
