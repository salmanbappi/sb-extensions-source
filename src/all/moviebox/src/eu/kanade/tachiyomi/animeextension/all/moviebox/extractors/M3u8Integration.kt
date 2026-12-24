// ============================================================================
// Vendored from lib/m3u8server/M3u8Integration.kt via `cli.py vendor`
// Original Package: aniyomi.lib.m3u8server
// Managed Vendor Copy — Safe to customize locally without breaking other sources
// ============================================================================

package eu.kanade.tachiyomi.animeextension.all.moviebox.extractors

import eu.kanade.tachiyomi.animesource.model.Video
import okhttp3.OkHttpClient

/**
 * M3U8 Server integration with Q1N extension
 *
 * @param client the primary OkHttp client used for upstream fetches; may
 *   carry a Cloudflare-solve interceptor.
 * @param fallbackClient optional secondary OkHttp client consulted when
 *   the primary client throws on a Cloudflare-solve failure. Should be
 *   CF-interceptor-free; supplies the header-gated retry leg.
 */
class M3u8Integration(
    client: OkHttpClient,
    fallbackClient: OkHttpClient? = null,
    private val serverManager: M3u8ServerManager = M3u8ServerManager(client, fallbackClient),
) {

    private fun initializeServer() {
        if (!serverManager.isRunning()) {
            try {
                serverManager.startServer() // Uses random port by default
            } catch (_: Exception) {
                // Ignore startup failure
            }
        }
    }

    /**
     * Processes an M3U8 video through the local server. The original
     * [Video.headers] is consulted to derive `Referer`, `User-Agent`, and
     * `Cookie`, which are then re-encoded into the proxied URL so the m3u8
     * server can re-issue them on the upstream fetch even if the media player
     * (mpv / ExoPlayer) does not carry them through to localhost.
     *
     * The Cookie leg matters for CDNs gated by a signed edge-cache cookie
     * (e.g. MovieBox `sbcdn2.hakunaymatata.com` streams, whose `signCookie`
     * from the play-info API is required on every playlist and segment
     * request — dropping it yields HTTP 403 ACCESS DENIED).
     */
    private fun processM3u8Video(originalVideo: Video): Video {
        val referer = originalVideo.headers?.get("Referer")
        val userAgent = originalVideo.headers?.get("User-Agent")
        val cookie = originalVideo.headers?.get("Cookie")
        val processedUrl = serverManager.processM3u8Url(originalVideo.videoUrl, referer, userAgent, cookie)
        return Video(
            videoUrl = processedUrl ?: originalVideo.videoUrl,
            videoTitle = originalVideo.videoTitle,
            subtitleTracks = originalVideo.subtitleTracks,
            audioTracks = originalVideo.audioTracks,
            headers = originalVideo.headers,
        )
    }

    /**
     * Processes a list of videos, identifying and processing only M3U8 files.
     * The M3U8 files should be a direct link to the M3U8 file which consists of segments, not a playlist.
     * @param videos Original video list
     * @param shouldProcess Optional predicate to skip proxying videos whose
     *   required custom headers cannot be forwarded by the proxy (for example
     *   an X-MB-Token header). Those are played directly with Video.headers.
     * @return Processed video list
     */
    fun processVideoList(videos: List<Video>, shouldProcess: (Video) -> Boolean = { true }): List<Video> {
        if (videos.none { isM3u8Url(it.videoUrl) && shouldProcess(it) }) return videos

        initializeServer()
        return videos.map { video ->
            if (isM3u8Url(video.videoUrl) && shouldProcess(video)) {
                processM3u8Video(video)
            } else {
                video
            }
        }
    }

    /**
     * Checks if a URL is an M3U8 file
     * @param url URL to check
     * @return true if it's an M3U8
     */
    private fun isM3u8Url(url: String): Boolean {
        val m3u8Regex = Regex("""\.m3u8($|\?|#)""", RegexOption.IGNORE_CASE)
        return m3u8Regex.containsMatchIn(url) ||
            url.contains("application/vnd.apple.mpegurl", ignoreCase = true)
    }

    /**
     * Gets server information
     * @return String with server information
     */
    fun getServerInfo(): String = serverManager.getServerInfo()

    /**
     * Stops the server
     */
    fun stopServer() {
        serverManager.stopServer()
    }

    /**
     * Checks if the server is running
     * @return true if it's running
     */
    fun isServerRunning(): Boolean = serverManager.isRunning()
}
