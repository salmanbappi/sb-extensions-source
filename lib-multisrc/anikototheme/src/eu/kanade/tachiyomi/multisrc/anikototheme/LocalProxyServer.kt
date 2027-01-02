package eu.kanade.tachiyomi.multisrc.anikototheme

import android.app.Application
import android.util.Log
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Track
import extensions.utils.WebViewFetcher
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class LocalProxyServer(
    client: OkHttpClient,
    private val segmentHeaders: Headers,
    private val webViewFetcher: WebViewFetcher? = null,
) {
    companion object {
        private const val IDLE_TIMEOUT_MS = 600_000L
        private const val MAX_CACHE_ENTRIES = 30
        private const val MAX_RAM_SEGMENT_BYTES = 4 * 1024 * 1024
        private const val MAX_CONCURRENT_PREFETCHES = 2
        private const val MAX_GLOBAL_PREFETCHES = 2
        private const val DOWNLOADER_CONCURRENCY_THRESHOLD = 3
        private const val WEBVIEW_SEGMENT_TIMEOUT_MS = 20_000L
        private const val SOCKET_READ_TIMEOUT_MS = 120_000

        // Hosters (VidTube/Kiwi/MegaPlay) mint segment URLs that expire some minutes after the
        // playlist is resolved. Re-fetch the variant playlist on this cadence while playing so
        // segments past ~20 minutes keep valid URLs instead of 403ing and killing playback.
        private const val VARIANT_REFRESH_INTERVAL_MS = 120_000L

        // How long a player-facing segment fetch waits for an in-flight background refresh to
        // finish before trying its own re-mint.
        private const val REFRESH_WAIT_MAX_MS = 10_000L
        private const val TAG = "AnikotoProxy"

        /** Statuses that mean "the CDN wants a real browser" rather than a bad URL or IP rate limit. */
        private val BROWSER_FALLBACK_CODES = setOf(403, 503)

        private val instanceCounter = AtomicLong(0L)
        private val globalActivePrefetches = AtomicInteger(0)
    }

    private val instanceId = instanceCounter.incrementAndGet()
    private val fetchClient: OkHttpClient = client

    var prefetchCount: Int = 10
    private val running = AtomicBoolean(false)
    private val lastActivityMs = AtomicLong(System.currentTimeMillis())
    private val executor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "AnikotoProxy-Worker").apply { isDaemon = true }
    }

    private val idleMonitorThread = Thread({ idleMonitor() }, "AnikotoProxy-IdleMonitor").apply {
        isDaemon = true
    }

    private val proxyCacheDir: File by lazy {
        val baseDir = try {
            Injekt.get<Application>().cacheDir
        } catch (_: Exception) {
            File(System.getProperty("java.io.tmpdir") ?: "/tmp")
        }
        File(baseDir, "anikoto_proxy_cache/s_$instanceId").apply { mkdirs() }
    }

    private data class CachedSegment(
        val file: File? = null,
        val data: ByteArray? = null,
        val size: Long,
    )

    private val segmentCache = ConcurrentHashMap<String, CachedSegment>()
    private val cacheOrder = Collections.synchronizedList(mutableListOf<String>())

    private val fetching = ConcurrentHashMap<String, Boolean>()
    private val prefetchGeneration = AtomicLong(0L)
    private val activePrefetches = AtomicLong(0L)

    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null

    var playlist: Playlist? = null

    /**
     * Full re-resolve hook, wired by the theme. Re-runs hoster resolution from the original
     * iframe URL so the proxy can mint a brand-new URL chain (master + variant + segments) when
     * both the captured variant and master playlist URLs have expired mid-playback.
     */
    @Volatile
    var reResolveStream: ((stream: AudioStream) -> AudioStream?)? = null

    private val variantStates = ConcurrentHashMap<String, VariantState>()
    private val audioStates = ConcurrentHashMap<String, AudioRenditionState>()

    val port: Int
        get() = serverSocket?.localPort ?: -1

    val baseUrl: String
        get() = "http://127.0.0.1:$port"

    val isRunning: Boolean
        get() = running.get()

    private fun logi(msg: String) = Log.i(TAG, msg)
    private fun logw(msg: String) = Log.w(TAG, msg)
    private fun loge(msg: String) = Log.e(TAG, msg)

    data class VariantData(
        val quality: String,
        val bandwidth: Int,
        val resolution: Int,
        val segments: List<SegmentInfo>,
        val playlistUrl: String = "",
        val masterUrl: String = "",
        val initMapUrl: String? = null,
    )

    data class SegmentInfo(
        val url: String,
        val duration: Double,
        val byteRange: String? = null,
    )

    data class AudioRenditionData(
        val name: String,
        val language: String,
        val playlistUrl: String,
        val masterUrl: String = "",
        val segments: List<SegmentInfo> = emptyList(),
        val initMapUrl: String? = null,
    )

    data class SubtitleData(
        val url: String,
        val label: String,
        val language: String,
    )

    data class AudioStream(
        val streamId: String,
        val audioType: String,
        val audioLabel: String,
        val hosterName: String,
        val variants: List<VariantData>,
        val audioTracks: List<AudioRenditionData> = emptyList(),
        val subtitles: List<SubtitleData>,
        val headers: Headers,
        val iframeUrl: String = "",
        val thumbnailsVttUrl: String? = null,
        val timestamps: List<TimeStamp> = emptyList(),
        val serverId: String = "",
        val epUrl: String = "",
    )

    data class Playlist(
        val streams: List<AudioStream>,
    )

    private class VariantState(seed: VariantData, headers: Headers) {
        @Volatile
        var playlistUrl: String = seed.playlistUrl

        @Volatile
        var masterUrl: String = seed.masterUrl

        @Volatile
        var headers: Headers = headers

        @Volatile
        var initMapUrl: String? = seed.initMapUrl

        val quality: String = seed.quality

        @Volatile
        var refreshedAtMs: Long = System.currentTimeMillis()

        val segments: MutableList<SegmentInfo> = CopyOnWriteArrayList(seed.segments)
        val refreshInProgress = AtomicBoolean(false)
    }

    private class AudioRenditionState(seed: AudioRenditionData, headers: Headers) {
        @Volatile
        var playlistUrl: String = seed.playlistUrl

        @Volatile
        var masterUrl: String = seed.masterUrl

        @Volatile
        var headers: Headers = headers

        @Volatile
        var initMapUrl: String? = seed.initMapUrl

        val name: String = seed.name
        val language: String = seed.language

        @Volatile
        var refreshedAtMs: Long = System.currentTimeMillis()

        val segments: MutableList<SegmentInfo> = CopyOnWriteArrayList(seed.segments)
        val refreshInProgress = AtomicBoolean(false)
    }

    fun clearCache() {
        synchronized(cacheOrder) {
            segmentCache.values.forEach { runCatching { it.file?.delete() } }
            segmentCache.clear()
            cacheOrder.clear()
        }
        runCatching {
            proxyCacheDir.listFiles()?.forEach { it.delete() }
        }
    }

    fun start() {
        if (running.get()) return
        clearCache()
        variantStates.clear()
        audioStates.clear()
        val ss = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        ss.soTimeout = 0
        serverSocket = ss
        running.set(true)
        lastActivityMs.set(System.currentTimeMillis())

        acceptThread = Thread({ acceptLoop() }, "AnikotoProxy-Accept").apply {
            isDaemon = true
            start()
        }
        idleMonitorThread.start()
        logi("Proxy server started on $baseUrl (prefetch=$prefetchCount% of total segments)")
    }

    fun stop() {
        if (running.getAndSet(false)) {
            logi("Stopping proxy server")
            runCatching { serverSocket?.close() }
            runCatching { acceptThread?.interrupt() }
            runCatching { executor.shutdownNow() }
            reResolveStream = null
            clearCache()
            runCatching { proxyCacheDir.delete() }
            fetching.clear()
            variantStates.clear()
            audioStates.clear()
            prefetchGeneration.incrementAndGet()
            activePrefetches.set(0L)
        }
    }

    fun onQualitySwitch() {
        logi("Quality switch — canceling prefetches, bumping generation")
        prefetchGeneration.incrementAndGet()
        fetching.clear()
    }

    private fun touchActivity() {
        lastActivityMs.set(System.currentTimeMillis())
    }

    private fun idleMonitor() {
        while (running.get()) {
            try {
                Thread.sleep(5_000L)
                val idleMs = System.currentTimeMillis() - lastActivityMs.get()
                if (idleMs > IDLE_TIMEOUT_MS) {
                    logi("Idle ${idleMs / 1000}s — auto-shutting down")
                    stop()
                    return
                }
            } catch (_: InterruptedException) {
                break
            }
        }
    }

    private fun acceptLoop() {
        val ss = serverSocket ?: return
        while (running.get()) {
            try {
                val socket = ss.accept()
                socket.soTimeout = SOCKET_READ_TIMEOUT_MS
                executor.execute { handleClient(socket) }
            } catch (e: Exception) {
                if (running.get()) loge("accept() failed: ${e.message}")
                break
            }
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            val input = s.getInputStream().buffered()
            val output = s.getOutputStream()
            val line = readLine(input) ?: return
            touchActivity()
            val parts = line.split(" ")
            if (parts.size >= 3 && (parts[0] == "GET" || parts[0] == "HEAD")) {
                val method = parts[0]
                val path = parts[1].substringBefore('?')
                while (true) {
                    val nextLine = readLine(input)
                    if (nextLine.isNullOrEmpty()) break
                }
                val responseOutput = if (method == "HEAD") HeaderOnlyOutputStream(output) else output
                runCatching {
                    routeRequest(path, responseOutput)
                }.onFailure { e ->
                    loge("Route error for $path: ${e.message}")
                    runCatching { sendError(responseOutput, 500, "Internal Server Error: ${e.message}") }
                }
            } else {
                sendError(output, 405, "Method Not Allowed")
            }
        }
    }

    private fun routeRequest(path: String, output: OutputStream) {
        val parts = path.trim('/').split('/')
        when {
            parts.size >= 3 && parts[0] == "variant" -> {
                serveVariantPlaylist(parts[1], parts[2].removeSuffix(".m3u8"), output)
            }

            parts.size >= 4 && parts[0] == "seg" -> {
                val index = parts[3].toIntOrNull()
                    ?: return sendError(output, 400, "Bad segment index")
                serveSegment(parts[1], parts[2], index, output)
            }

            parts.size >= 3 && parts[0] == "audio" -> {
                val audioIdx = parts[2].removeSuffix(".m3u8").toIntOrNull()
                    ?: return sendError(output, 400, "Bad audio index")
                serveAudioPlaylist(parts[1], audioIdx, output)
            }

            parts.size >= 4 && parts[0] == "aseg" -> {
                val audioIdx = parts[2].toIntOrNull()
                    ?: return sendError(output, 400, "Bad audio index")
                val segIdx = parts[3].toIntOrNull()
                    ?: return sendError(output, 400, "Bad segment index")
                serveAudioSegment(parts[1], audioIdx, segIdx, output)
            }

            parts.size >= 3 && parts[0] == "sub" -> {
                val subIndex = parts[2].toIntOrNull()
                    ?: return sendError(output, 400, "Bad subtitle index")
                serveSubtitle(parts[1], subIndex, output)
            }

            else -> sendError(output, 404, "Not Found: $path")
        }
    }

    private fun findStream(streamId: String): AudioStream? = playlist?.streams?.firstOrNull { it.streamId == streamId }

    private fun serveVariantPlaylist(streamId: String, quality: String, output: OutputStream) {
        val stream = findStream(streamId)
            ?: return sendError(output, 404, "Stream not found: $streamId")
        val variant = stream.variants.firstOrNull { it.quality == quality }
            ?: return sendError(output, 404, "Quality not found: $quality")
        val state = variantState(stream, variant)

        val maxDuration = state.segments.maxOfOrNull { it.duration } ?: 0.0
        val targetDuration = maxDuration.toInt() + 1

        val sb = buildString {
            append("#EXTM3U\n")
            append("#EXT-X-VERSION:3\n")
            append("#EXT-X-TARGETDURATION:$targetDuration\n")
            append("#EXT-X-MEDIA-SEQUENCE:0\n")
            state.segments.forEachIndexed { i, seg ->
                append("#EXTINF:${seg.duration},\n")
                append("$baseUrl/seg/$streamId/$quality/$i\n")
            }
            append("#EXT-X-ENDLIST\n")
        }
        sendText(output, "application/vnd.apple.mpegurl", sb)
    }

    private fun serveAudioPlaylist(streamId: String, audioIdx: Int, output: OutputStream) {
        val stream = findStream(streamId)
            ?: return sendError(output, 404, "Stream not found: $streamId")
        val rendition = stream.audioTracks.getOrNull(audioIdx)
            ?: return sendError(output, 404, "Audio track $audioIdx not found")
        val state = audioState(stream, audioIdx, rendition)
        if (state.segments.isEmpty()) {
            refreshAudioSegments(stream, audioIdx, state)
        }
        if (state.segments.isEmpty()) {
            return sendError(output, 502, "No segments for audio track $audioIdx")
        }
        val maxDuration = state.segments.maxOfOrNull { it.duration } ?: 0.0
        val targetDuration = maxDuration.toInt() + 1
        val sb = buildString {
            append("#EXTM3U\n")
            append("#EXT-X-VERSION:3\n")
            append("#EXT-X-TARGETDURATION:$targetDuration\n")
            append("#EXT-X-MEDIA-SEQUENCE:0\n")
            state.segments.forEachIndexed { i, seg ->
                append("#EXTINF:${seg.duration},\n")
                append("$baseUrl/aseg/$streamId/$audioIdx/$i\n")
            }
            append("#EXT-X-ENDLIST\n")
        }
        sendText(output, "application/vnd.apple.mpegurl", sb)
    }

    private fun serveAudioSegment(streamId: String, audioIdx: Int, index: Int, output: OutputStream) {
        val stream = findStream(streamId)
            ?: return sendError(output, 404, "Stream not found: $streamId")
        val rendition = stream.audioTracks.getOrNull(audioIdx)
            ?: return sendError(output, 404, "Audio track $audioIdx not found")
        val state = audioState(stream, audioIdx, rendition)
        if (state.segments.isEmpty()) {
            refreshAudioSegments(stream, audioIdx, state)
        }
        if (index !in state.segments.indices) {
            return sendError(output, 404, "Audio segment $index not found")
        }
        val cacheKey = "a/$streamId/$audioIdx/$index"
        touchActivity()
        serveCachedIfPresent(cacheKey, output)?.let { return }

        fetching[cacheKey] = true
        try {
            val seg = state.segments.getOrNull(index)
                ?: return sendError(output, 404, "Audio segment $index unavailable")
            val segBytes = try {
                fetchSegment(seg.url, state.headers, retry = true)
            } catch (e: UpstreamHttpException) {
                if (e.code == 429) throw e
                logw("Audio segment $cacheKey failed (${e.message}) — refreshing audio playlist")
                if (!refreshAudioSegments(stream, audioIdx, state)) throw e
                val refreshed = state.segments.getOrNull(index) ?: throw e
                fetchSegment(refreshed.url, state.headers, retry = true)
            } catch (e: Exception) {
                logw("Audio segment $cacheKey failed (${e.message}) — refreshing audio playlist")
                if (!refreshAudioSegments(stream, audioIdx, state)) throw e
                val refreshed = state.segments.getOrNull(index) ?: throw e
                fetchSegment(refreshed.url, state.headers, retry = true)
            }
            val offset = detectSegmentOffset(segBytes)
            requireValidSegment(segBytes, offset, cacheKey)
            sendBytes(output, "video/MP2T", segBytes, offset)
            // Skip disk/RAM caching when a multi-threaded downloader is actively pulling segments
            if (fetching.size < DOWNLOADER_CONCURRENCY_THRESHOLD) {
                cacheSegment(cacheKey, segBytes, offset)
            }
        } catch (e: UpstreamHttpException) {
            loge("Audio segment fetch failed ($cacheKey): ${e.message}")
            if (e.code == 429) {
                sendError(output, 429, "Too Many Requests", e.retryAfter)
            } else {
                sendError(output, 502, "Fetch error: ${e.message}")
            }
        } catch (e: Exception) {
            loge("Audio segment fetch failed ($cacheKey): ${e.message}")
            sendError(output, 502, "Fetch error: ${e.message}")
        } finally {
            fetching.remove(cacheKey)
        }
    }

    private fun serveCachedIfPresent(cacheKey: String, output: OutputStream): Unit? {
        val cached = segmentCache[cacheKey] ?: return null
        return when {
            cached.data != null -> {
                sendBytes(output, "video/MP2T", cached.data)
                Unit
            }

            cached.file != null && cached.file.exists() -> {
                sendFile(output, "video/MP2T", cached.file)
                Unit
            }

            else -> null
        }
    }

    private fun serveSegment(streamId: String, quality: String, index: Int, output: OutputStream) {
        val stream = findStream(streamId)
            ?: return sendError(output, 404, "Stream not found: $streamId")
        val variant = stream.variants.firstOrNull { it.quality == quality }
            ?: return sendError(output, 404, "Quality not found: $quality")
        val state = variantState(stream, variant)
        if (index !in state.segments.indices) {
            return sendError(output, 404, "Segment $index not found")
        }

        val cacheKey = "$streamId/$quality/$index"
        touchActivity()
        serveCachedIfPresent(cacheKey, output)?.let {
            maybeRefreshVariant(stream, state)
            triggerPrefetch(state, streamId, quality, index)
            return
        }

        if (fetching[cacheKey] == true) {
            var waited = 0
            while (fetching[cacheKey] == true && waited < 15_000) {
                Thread.sleep(50L)
                waited += 50
            }
            serveCachedIfPresent(cacheKey, output)?.let {
                maybeRefreshVariant(stream, state)
                triggerPrefetch(state, streamId, quality, index)
                return
            }
            logw("FETCH WAIT FAILED, fetching synchronously: $cacheKey")
        }

        fetching[cacheKey] = true
        try {
            maybeRefreshVariant(stream, state)
            val segBytes = fetchSegmentWithRemint(state, index, stream)
            val offset = detectSegmentOffset(segBytes)
            requireValidSegment(segBytes, offset, cacheKey)
            val servedSize = segBytes.size - offset
            val firstByte = if (servedSize > 0) segBytes[offset] else 0.toByte()
            if (firstByte != 0x47.toByte() && servedSize > 0) {
                val hexStr = segBytes.copyOfRange(offset, min(offset + 8, segBytes.size))
                    .joinToString("") { String.format("%02x", it) }
                logw("segment $cacheKey doesn't start with 0x47 (first 8 bytes: $hexStr)")
            }
            sendBytes(output, "video/MP2T", segBytes, offset)
            // Skip disk/RAM caching when a multi-threaded downloader is actively pulling segments
            if (fetching.size < DOWNLOADER_CONCURRENCY_THRESHOLD) {
                cacheSegment(cacheKey, segBytes, offset)
            }
            triggerPrefetch(state, streamId, quality, index)
        } catch (e: UpstreamHttpException) {
            loge("Segment fetch failed ($cacheKey): ${e.message}")
            if (e.code == 429) {
                sendError(output, 429, "Too Many Requests", e.retryAfter)
            } else {
                sendError(output, 502, "Fetch error: ${e.message}")
            }
        } catch (e: Exception) {
            loge("Segment fetch failed ($cacheKey): ${e.message}")
            sendError(output, 502, "Fetch error: ${e.message}")
        } finally {
            fetching.remove(cacheKey)
        }
    }

    /**
     * Fetches a segment and aggressively escalates through the full URL chain when it fails:
     * retry the current segment, refresh the variant, re-mint the variant through the master, then
     * fully re-resolve the hoster.
     */
    private fun fetchSegmentWithRemint(
        state: VariantState,
        index: Int,
        stream: AudioStream,
    ): ByteArray {
        val firstUrl = state.segments.getOrNull(index)?.url
            ?: throw RuntimeException("Segment $index no longer available")
        try {
            return fetchSegment(firstUrl, state.headers, retry = true)
        } catch (firstError: Exception) {
            if (firstError is UpstreamHttpException && firstError.code == 429) throw firstError
            logw("Segment $index failed (${firstError.message}) — forcing URL-chain re-mint")
            if (!refreshVariant(stream, state, waitForExisting = true)) throw firstError
        }

        val variantUrl = state.segments.getOrNull(index)?.url
            ?: throw RuntimeException("Segment $index unavailable after variant refresh")
        try {
            return fetchSegment(variantUrl, state.headers, retry = true)
        } catch (variantError: Exception) {
            if (variantError is UpstreamHttpException && variantError.code == 429) throw variantError
            logw("Segment $index still failed (${variantError.message}) — forcing master/full re-mint")
            if (!refreshVariant(stream, state, waitForExisting = true, startAtMaster = true)) throw variantError
        }

        val reResolvedUrl = state.segments.getOrNull(index)?.url
            ?: throw RuntimeException("Segment $index unavailable after full re-mint")
        return fetchSegment(reResolvedUrl, state.headers, retry = true)
    }

    private fun isWafBlockedHost(url: String): Boolean = url.contains("mewstream.buzz", ignoreCase = true) ||
        url.contains("voltara.click", ignoreCase = true) ||
        url.contains("zaptrix.buzz", ignoreCase = true)

    private fun variantState(stream: AudioStream, variant: VariantData): VariantState = variantStates.computeIfAbsent("${stream.streamId}/${variant.quality}") {
        VariantState(variant, stream.headers)
    }

    private fun audioState(
        stream: AudioStream,
        audioIdx: Int,
        rendition: AudioRenditionData,
    ): AudioRenditionState = audioStates.computeIfAbsent("${stream.streamId}/$audioIdx") {
        AudioRenditionState(rendition, stream.headers)
    }

    private fun maybeRefreshVariant(stream: AudioStream, state: VariantState) {
        if (System.currentTimeMillis() - state.refreshedAtMs < VARIANT_REFRESH_INTERVAL_MS) return
        val gen = prefetchGeneration.get()
        executor.execute {
            if (prefetchGeneration.get() == gen) {
                refreshVariant(stream, state)
            }
        }
    }

    private fun refreshVariant(
        stream: AudioStream,
        state: VariantState,
        waitForExisting: Boolean = false,
        startAtMaster: Boolean = false,
    ): Boolean {
        if (!state.refreshInProgress.compareAndSet(false, true)) {
            if (!waitForExisting) return true
            val startedAt = System.currentTimeMillis()
            while (state.refreshInProgress.get() && System.currentTimeMillis() - startedAt < REFRESH_WAIT_MAX_MS) {
                Thread.sleep(50L)
            }
            return !state.refreshInProgress.get() &&
                System.currentTimeMillis() - state.refreshedAtMs < VARIANT_REFRESH_INTERVAL_MS
        }

        try {
            if (!startAtMaster && refreshFromVariantUrl(state, state.headers)) {
                logi("VARIANT REFRESHED: ${stream.streamId}/${state.quality} → ${state.segments.size} segments")
                return true
            }

            logw("Variant URL refresh failed; trying master re-mint for ${stream.streamId}/${state.quality}")
            if (refreshFromMasterUrl(state, state.headers)) {
                logi("MASTER RE-MINTED: ${stream.streamId}/${state.quality} → ${state.segments.size} segments")
                return true
            }

            logw("Master re-mint failed; fully re-resolving ${stream.streamId}/${state.quality}")
            if (refreshFromResolvedStream(stream, state)) {
                logi("FULL RE-RESOLVE SUCCEEDED: ${stream.streamId}/${state.quality} → ${state.segments.size} segments")
                return true
            }
        } catch (e: Exception) {
            logw("URL-chain refresh failed: ${e.message}")
        } finally {
            state.refreshInProgress.set(false)
        }
        return false
    }

    private fun refreshAudioSegments(
        stream: AudioStream,
        audioIdx: Int,
        state: AudioRenditionState,
    ): Boolean {
        if (!state.refreshInProgress.compareAndSet(false, true)) {
            val startedAt = System.currentTimeMillis()
            while (state.refreshInProgress.get() && System.currentTimeMillis() - startedAt < REFRESH_WAIT_MAX_MS) {
                Thread.sleep(50L)
            }
            return state.segments.isNotEmpty()
        }
        try {
            val directUrl = state.playlistUrl.takeIf { it.isNotBlank() }
            if (directUrl != null && refreshAudioFromPlaylistUrl(state, directUrl, state.headers)) {
                return true
            }
            if (refreshAudioFromMasterUrl(state, state.headers)) {
                return true
            }
            return refreshAudioFromResolvedStream(stream, audioIdx, state)
        } catch (e: Exception) {
            logw("Audio playlist refresh failed (${e.message})")
            return false
        } finally {
            state.refreshInProgress.set(false)
        }
    }

    private fun refreshAudioFromPlaylistUrl(
        state: AudioRenditionState,
        url: String,
        headers: Headers,
    ): Boolean = try {
        val fresh = HlsPlaylistParser.parseVariantSegments(fetchPlaylistText(url, headers), url)
        if (fresh.isEmpty()) {
            false
        } else {
            for (i in fresh.indices) {
                if (i < state.segments.size) state.segments[i] = fresh[i] else state.segments.add(fresh[i])
            }
            state.refreshedAtMs = System.currentTimeMillis()
            true
        }
    } catch (e: Exception) {
        logw("Audio playlist URL refresh failed (${e.message})")
        false
    }

    private fun refreshAudioFromMasterUrl(state: AudioRenditionState, headers: Headers): Boolean {
        val masterUrl = state.masterUrl.takeIf { it.isNotBlank() } ?: return false
        return try {
            val renditions = HlsPlaylistParser.parseAudioRenditions(fetchPlaylistText(masterUrl, headers), masterUrl)
            val match = renditions.firstOrNull {
                it.name.equals(state.name, ignoreCase = true) &&
                    it.language.equals(state.language, ignoreCase = true)
            } ?: renditions.firstOrNull { it.name.equals(state.name, ignoreCase = true) }
                ?: renditions.firstOrNull { state.language.isNotBlank() && it.language.equals(state.language, ignoreCase = true) }
                ?: return false
            if (!refreshAudioFromPlaylistUrl(state, match.url, headers)) return false
            state.playlistUrl = match.url
            true
        } catch (e: Exception) {
            logw("Audio master refresh failed (${e.message})")
            false
        }
    }

    private fun refreshAudioFromResolvedStream(
        stream: AudioStream,
        audioIdx: Int,
        state: AudioRenditionState,
    ): Boolean {
        val resolver = reResolveStream ?: return false
        return try {
            val resolved = resolver(stream) ?: return false
            val match = resolved.audioTracks.firstOrNull {
                it.name.equals(state.name, ignoreCase = true) &&
                    it.language.equals(state.language, ignoreCase = true)
            } ?: resolved.audioTracks.getOrNull(audioIdx) ?: return false
            val refreshed = refreshAudioFromPlaylistUrl(state, match.playlistUrl, resolved.headers)
            if (!refreshed) return false
            state.playlistUrl = match.playlistUrl
            state.masterUrl = match.masterUrl
            state.headers = resolved.headers
            true
        } catch (e: Exception) {
            logw("Audio full stream re-resolve failed (${e.message})")
            false
        }
    }

    private fun refreshFromVariantUrl(state: VariantState, headers: Headers): Boolean {
        val url = state.playlistUrl.takeIf { it.isNotBlank() } ?: return false
        return try {
            val fresh = HlsPlaylistParser.parseVariantSegments(fetchPlaylistText(url, headers), url)
            updateVariantState(state, fresh)
        } catch (e: Exception) {
            logw("Variant playlist refresh failed (${e.message})")
            false
        }
    }

    private fun refreshFromMasterUrl(state: VariantState, headers: Headers): Boolean {
        val masterUrl = state.masterUrl.takeIf { it.isNotBlank() } ?: return false
        return try {
            val master = HlsPlaylistParser.parseMasterPlaylist(fetchPlaylistText(masterUrl, headers), masterUrl)
            val variant = selectMatchingVariant(master, state.quality) ?: return false
            val fresh = HlsPlaylistParser.parseVariantSegments(fetchPlaylistText(variant.url, headers), variant.url)
            if (fresh.isEmpty()) return false
            state.playlistUrl = variant.url
            updateVariantState(state, fresh)
        } catch (e: Exception) {
            logw("Master playlist refresh failed (${e.message})")
            false
        }
    }

    private fun refreshFromResolvedStream(stream: AudioStream, state: VariantState): Boolean {
        val resolver = reResolveStream ?: return false
        return try {
            val resolved = resolver(stream) ?: return false
            val variant = resolved.variants.firstOrNull { it.quality == state.quality }
                ?: selectClosestVariant(resolved.variants, state.quality)
                ?: return false
            if (variant.segments.isEmpty()) return false
            state.playlistUrl = variant.playlistUrl
            state.masterUrl = variant.masterUrl
            state.headers = resolved.headers
            updateVariantState(state, variant.segments)
        } catch (e: Exception) {
            logw("Full stream re-resolve failed (${e.message})")
            false
        }
    }

    private fun updateVariantState(state: VariantState, fresh: List<SegmentInfo>): Boolean {
        if (fresh.isEmpty()) return false
        for (i in fresh.indices) {
            if (i < state.segments.size) state.segments[i] = fresh[i] else state.segments.add(fresh[i])
        }
        state.refreshedAtMs = System.currentTimeMillis()
        return true
    }

    private fun selectMatchingVariant(variants: List<VariantInfo>, quality: String): VariantInfo? {
        val target = quality.filter(Char::isDigit).toIntOrNull() ?: 0
        return variants.firstOrNull { it.quality == quality }
            ?: variants.minByOrNull { abs(it.resolution - target) }
    }

    private fun selectClosestVariant(variants: List<VariantData>, quality: String): VariantData? {
        val target = quality.filter(Char::isDigit).toIntOrNull() ?: 0
        return variants.minByOrNull { abs(it.resolution - target) }
    }

    private fun fetchPlaylistText(url: String, headers: Headers): String {
        if (isWafBlockedHost(url) && webViewFetcher != null) {
            return webViewFetcher.fetchText(url)
        }
        val request = Request.Builder().url(url).headers(headers).build()
        try {
            fetchClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw UpstreamHttpException(
                        code = response.code,
                        url = url,
                        message = "Upstream ${response.code}",
                        retryAfter = response.header("Retry-After"),
                    )
                }
                val text = response.body.string()
                if (!text.trimStart().startsWith("#EXTM3U")) {
                    throw RuntimeException("Not an m3u8 (starts with ${text.take(30)})")
                }
                return text
            }
        } catch (e: UpstreamHttpException) {
            if (e.code !in BROWSER_FALLBACK_CODES) throw e
            return fetchPlaylistViaWebView(url, e)
        } catch (e: Exception) {
            return fetchPlaylistViaWebView(url, e)
        }
    }

    private fun fetchPlaylistViaWebView(url: String, cause: Exception): String {
        val fallback = webViewFetcher
            ?: throw (cause as? RuntimeException ?: RuntimeException(cause.message, cause))
        logi("fetchPlaylistText: ${cause.message?.take(50)} — retrying via WebView for ${url.take(60)}")
        val text = fallback.fetchText(url)
        if (!text.trimStart().startsWith("#EXTM3U")) {
            throw RuntimeException("WebView response is not an m3u8 (starts with ${text.take(30)})")
        }
        return text
    }

    private class UpstreamHttpException(
        val code: Int,
        val url: String,
        message: String,
        val retryAfter: String? = null,
    ) : RuntimeException(message)

    private fun fetchSegment(url: String, headers: Headers, retry: Boolean = true): ByteArray {
        if (isWafBlockedHost(url) && webViewFetcher != null) {
            return webViewFetcher.fetchBytes(url, WEBVIEW_SEGMENT_TIMEOUT_MS)
        }
        val request = Request.Builder().url(url).headers(headers).build()
        var lastError: Exception? = null
        var usedWebView = false
        val attempts = if (retry) 3 else 1
        for (i in 0 until attempts) {
            try {
                fetchClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw UpstreamHttpException(
                            code = response.code,
                            url = url,
                            message = "Upstream ${response.code}",
                            retryAfter = response.header("Retry-After"),
                        )
                    }
                    return response.body.bytes()
                }
            } catch (e: UpstreamHttpException) {
                // HTTP 429 is an IP/rate limit — retrying or calling WebView only extends the ban.
                if (e.code == 429) throw e
                lastError = e
                val browserNeeded = e.code in BROWSER_FALLBACK_CODES
                if (!usedWebView && browserNeeded && webViewFetcher != null) {
                    usedWebView = true
                    logi("fetchSegment: ${e.message?.take(50)} — retrying via WebView for ${url.take(60)}")
                    try {
                        return webViewFetcher.fetchBytes(url, WEBVIEW_SEGMENT_TIMEOUT_MS)
                    } catch (eFallback: Exception) {
                        loge("fetchSegment: WebView fallback also failed: ${eFallback.message}")
                        lastError = eFallback
                    }
                }
                logw("Fetch attempt ${i + 1} failed: ${e.message}")
                if (i < attempts - 1) Thread.sleep(500L)
            } catch (e: Exception) {
                lastError = e
                if (!usedWebView && webViewFetcher != null) {
                    usedWebView = true
                    logi("fetchSegment: ${e.message?.take(50)} — retrying via WebView for ${url.take(60)}")
                    try {
                        return webViewFetcher.fetchBytes(url, WEBVIEW_SEGMENT_TIMEOUT_MS)
                    } catch (eFallback: Exception) {
                        loge("fetchSegment: WebView fallback also failed: ${eFallback.message}")
                        lastError = eFallback
                    }
                }
                logw("Fetch attempt ${i + 1} failed: ${e.message}")
                if (i < attempts - 1) Thread.sleep(500L)
            }
        }
        throw lastError ?: RuntimeException("Unknown fetch error")
    }

    private fun triggerPrefetch(
        state: VariantState,
        streamId: String,
        quality: String,
        currentIndex: Int,
    ) {
        if (prefetchCount <= 0) return
        // Skip background prefetch when a multi-threaded downloader is already pulling segments
        if (fetching.size >= DOWNLOADER_CONCURRENCY_THRESHOLD) return
        val gen = prefetchGeneration.get()
        val totalSegs = state.segments.size
        if (totalSegs <= 0) return
        val prefetchAhead = max((prefetchCount * totalSegs) / 100, 1)
        val maxIndex = min(currentIndex + prefetchAhead, totalSegs - 1)
        var submitted = 0

        for (i in (currentIndex + 1)..maxIndex) {
            val key = "$streamId/$quality/$i"
            if (!segmentCache.containsKey(key) && fetching[key] != true) {
                submitted++
                if (submitted <= MAX_CONCURRENT_PREFETCHES) {
                    executor.execute {
                        triggerPrefetchTask(gen, key, streamId, state, i)
                    }
                } else {
                    break
                }
            }
        }
    }

    private fun triggerPrefetchTask(
        gen: Long,
        key: String,
        streamId: String,
        state: VariantState,
        index: Int,
    ) {
        if (prefetchGeneration.get() != gen) return
        if (fetching.size >= DOWNLOADER_CONCURRENCY_THRESHOLD) return
        if (segmentCache.containsKey(key) || fetching[key] == true) return
        val inFlight = activePrefetches.incrementAndGet()
        if (inFlight > MAX_CONCURRENT_PREFETCHES) {
            activePrefetches.decrementAndGet()
            return
        }
        val globalInFlight = globalActivePrefetches.incrementAndGet()
        if (globalInFlight > MAX_GLOBAL_PREFETCHES) {
            globalActivePrefetches.decrementAndGet()
            activePrefetches.decrementAndGet()
            return
        }
        fetching[key] = true
        try {
            if (prefetchGeneration.get() != gen) return
            val stream = findStream(streamId) ?: return
            maybeRefreshVariant(stream, state)
            val seg = state.segments.getOrNull(index) ?: return
            val bytes = try {
                fetchSegment(seg.url, state.headers, retry = false)
            } catch (e: UpstreamHttpException) {
                if (e.code == 429) throw e
                if (refreshVariant(stream, state, waitForExisting = true)) {
                    val reMinted = state.segments.getOrNull(index) ?: throw e
                    fetchSegment(reMinted.url, state.headers, retry = true)
                } else {
                    throw e
                }
            } catch (e: Exception) {
                if (refreshVariant(stream, state, waitForExisting = true)) {
                    val reMinted = state.segments.getOrNull(index) ?: throw e
                    fetchSegment(reMinted.url, state.headers, retry = true)
                } else {
                    throw e
                }
            }
            val offset = detectSegmentOffset(bytes)
            requireValidSegment(bytes, offset, key)
            cacheSegment(key, bytes, offset)
        } catch (e: Exception) {
            logw("PREFETCH FAILED: $key — ${e.message}")
        } finally {
            fetching.remove(key)
            globalActivePrefetches.decrementAndGet()
            activePrefetches.decrementAndGet()
        }
    }

    private fun serveSubtitle(streamId: String, subIndex: Int, output: OutputStream) {
        val stream = findStream(streamId)
            ?: return sendError(output, 404, "Stream not found: $streamId")
        val sub = stream.subtitles.getOrNull(subIndex)
            ?: return sendError(output, 404, "Subtitle $subIndex not found")

        val contentType = when {
            sub.url.substringBefore('?').endsWith(".ass", ignoreCase = true) ||
                sub.url.substringBefore('?').endsWith(".ssa", ignoreCase = true) -> "text/x-ssa"

            else -> "text/vtt"
        }

        try {
            val request = Request.Builder().url(sub.url).headers(stream.headers).build()
            val text = try {
                fetchClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        throw UpstreamHttpException(response.code, sub.url, "Subtitle HTTP ${response.code}")
                    }
                    response.body.string()
                }
            } catch (e: Exception) {
                val fallback = webViewFetcher ?: throw e
                fallback.fetchText(sub.url)
            }
            sendText(output, contentType, text)
        } catch (e: Exception) {
            loge("Subtitle fetch error: ${e.message}")
            sendError(output, 502, "Subtitle error: ${e.message}")
        }
    }

    fun getSubtitleTracks(streamId: String): List<Track> {
        val stream = findStream(streamId) ?: return emptyList()
        return stream.subtitles.mapIndexed { i, sub ->
            Track("$baseUrl/sub/$streamId/$i", sub.label)
        }
    }

    fun getAudioTracks(streamId: String): List<Track> {
        val stream = findStream(streamId) ?: return emptyList()
        return stream.audioTracks.mapIndexed { i, audio ->
            val label = audio.name.ifBlank { audio.language.ifBlank { "Audio ${i + 1}" } }
            Track("$baseUrl/audio/$streamId/$i.m3u8", label)
        }
    }

    private fun requireValidSegment(data: ByteArray, offset: Int, key: String) {
        val servedSize = data.size - offset
        if (servedSize <= 0) throw RuntimeException("Empty segment payload: $key")

        // Reject HTTP 200 anti-bot/HTML/JSON error pages while allowing binary MPEG-TS, fMP4, and AAC.
        if (data[offset] != 0x47.toByte() && looksLikeTextPayload(data, offset)) {
            val preview = data.copyOfRange(offset, min(offset + 64, data.size))
                .toString(Charsets.UTF_8)
                .replace(Regex("\\s+"), " ")
                .take(60)
            throw RuntimeException("Upstream returned a non-video page for $key: $preview")
        }
    }

    private fun looksLikeTextPayload(data: ByteArray, offset: Int): Boolean {
        val sample = data.copyOfRange(offset, min(offset + 32, data.size))
        if (sample.isEmpty()) return false
        return sample.all { it in 0x09..0x0D.toByte() || it in 0x20..0x7E.toByte() }
    }

    private fun cacheSegment(key: String, data: ByteArray, offset: Int) {
        val servedSize = data.size - offset
        if (servedSize <= 0) return

        try {
            val safeKey = key.replace("/", "_")
            val tempFile = File(proxyCacheDir, "seg_${safeKey}_${System.currentTimeMillis()}.tmp")
            tempFile.outputStream().use { os -> os.write(data, offset, servedSize) }

            val cached = CachedSegment(
                file = tempFile,
                data = when {
                    servedSize > MAX_RAM_SEGMENT_BYTES -> null
                    offset == 0 -> data
                    else -> data.copyOfRange(offset, data.size)
                },
                size = servedSize.toLong(),
            )

            synchronized(cacheOrder) {
                val existing = segmentCache.remove(key)
                if (existing != null) {
                    cacheOrder.remove(key)
                    existing.file?.delete()
                }
                while (cacheOrder.isNotEmpty() && segmentCache.size >= MAX_CACHE_ENTRIES) {
                    val evictedKey = cacheOrder.removeAt(0)
                    segmentCache.remove(evictedKey)?.file?.delete()
                }
                segmentCache[key] = cached
                cacheOrder.add(key)
            }
        } catch (e: Exception) {
            logw("Failed to write segment to disk cache: ${e.message}")
        }
    }

    private fun sendFile(output: OutputStream, contentType: String, file: File) {
        val length = file.length()
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: $length\r\n")
            append("Connection: close\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Access-Control-Allow-Origin: *\r\n\r\n")
        }
        try {
            output.write(header.toByteArray(Charsets.UTF_8))
            file.inputStream().use { input ->
                val buffer = ByteArray(16_384)
                var bytesRead: Int
                while (input.read(buffer).also { bytesRead = it } != -1) {
                    output.write(buffer, 0, bytesRead)
                }
            }
            output.flush()
        } catch (e: Exception) {
            logw("sendFile failed: ${e.message}")
        }
    }

    private fun detectSegmentOffset(data: ByteArray): Int {
        if (data.size < 8) return 0
        val isPng = data[0] == (-119).toByte() &&
            data[1] == 80.toByte() &&
            data[2] == 78.toByte() &&
            data[3] == 71.toByte()
        if (!isPng) return 0
        var videoStart = -1
        val length = data.size - 4
        for (i in 0 until length) {
            if (data[i] == 73.toByte() &&
                data[i + 1] == 69.toByte() &&
                data[i + 2] == 78.toByte() &&
                data[i + 3] == 68.toByte()
            ) {
                videoStart = i + 8
                break
            }
        }
        if (videoStart < 0 || videoStart >= data.size) return 0
        val tsLength = data.size - videoStart
        if (tsLength < 188) return videoStart
        val iMin = min(tsLength - 188, 400)
        for (offset in 0 until iMin) {
            val actualOffset = videoStart + offset
            if (data[actualOffset] == 0x47.toByte() && data[actualOffset + 188] == 0x47.toByte()) {
                return actualOffset
            }
        }
        return videoStart
    }

    private fun readLine(input: InputStream): String? {
        val baos = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (baos.size() == 0) null else baos.toString("UTF-8")
            }
            if (b == 10) return baos.toString("UTF-8")
            if (b != 13) baos.write(b)
        }
    }

    private fun sendText(output: OutputStream, contentType: String, text: String) {
        val body = text.toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Connection: close\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Access-Control-Allow-Origin: *\r\n\r\n")
        }
        try {
            output.write(header.toByteArray(Charsets.UTF_8))
            output.write(body)
            output.flush()
        } catch (e: Exception) {
            logw("sendText failed: ${e.message}")
        }
    }

    private fun sendBytes(output: OutputStream, contentType: String, body: ByteArray, offset: Int = 0) {
        val length = body.size - offset
        val header = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: $contentType\r\n")
            append("Content-Length: $length\r\n")
            append("Connection: close\r\n")
            append("Accept-Ranges: bytes\r\n")
            append("Cache-Control: no-cache\r\n")
            append("Access-Control-Allow-Origin: *\r\n\r\n")
        }
        try {
            output.write(header.toByteArray(Charsets.UTF_8))
            output.write(body, offset, length)
            output.flush()
        } catch (e: Exception) {
            logw("sendBytes failed: ${e.message}")
        }
    }

    private class HeaderOnlyOutputStream(private val delegate: OutputStream) : OutputStream() {
        private var headerEnded = false
        private var matched = 0

        override fun write(b: Int) {
            if (headerEnded) return
            delegate.write(b)
            advanceState(b and 0xFF)
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (headerEnded || len <= 0) return
            var end = off
            val limit = off + len
            while (end < limit) {
                val byteVal = b[end].toInt() and 0xFF
                end++
                advanceState(byteVal)
                if (headerEnded) break
            }
            delegate.write(b, off, end - off)
        }

        private fun advanceState(byteVal: Int) {
            if (matched == 3 && byteVal == 10) {
                headerEnded = true
                matched = 4
                return
            }
            matched = when (matched) {
                0 -> if (byteVal == 13) 1 else 0

                1 -> if (byteVal == 10) {
                    2
                } else if (byteVal == 13) {
                    1
                } else {
                    0
                }

                2 -> if (byteVal == 13) 3 else 0

                3 -> if (byteVal == 13) 1 else 0

                else -> 4
            }
        }

        override fun flush() = delegate.flush()
    }

    private fun sendError(output: OutputStream, code: Int, message: String, retryAfter: String? = null) {
        val body = "$code: $message\n".toByteArray(Charsets.UTF_8)
        val header = buildString {
            append("HTTP/1.1 $code $message\r\n")
            if (!retryAfter.isNullOrBlank()) {
                append("Retry-After: $retryAfter\r\n")
            }
            append("Content-Type: text/plain\r\n")
            append("Content-Length: ${body.size}\r\n")
            append("Connection: close\r\n\r\n")
        }
        try {
            output.write(header.toByteArray(Charsets.UTF_8))
            output.write(body)
            output.flush()
        } catch (_: Exception) {
            // ignore
        }
    }
}
