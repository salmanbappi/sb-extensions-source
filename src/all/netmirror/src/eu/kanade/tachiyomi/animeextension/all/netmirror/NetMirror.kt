package eu.kanade.tachiyomi.animeextension.all.netmirror

import android.app.Application
import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Base64
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.AnimeSourceFactory
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.cloudflareinterceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.NetworkHelper
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.model.VideoThumbnails
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.jsonInstance
import keiyoushi.utils.parseAs
import keiyoushi.utils.useAsJsoup
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit

class NetMirror : AnimeSourceFactory {
    override fun createSources(): List<AnimeSource> = listOf(
        CNCVerseSource("Netflix", "nf", "", 5181466391484419888L),
        CNCVerseSource("Prime Video", "pv", "", 5181466391484419889L),
        CNCVerseSource("Hotstar", "hs", "", 5181466391484419890L),
        CNCVerseSource("Disney", "dp", "disney", 5181466391484419891L),
        CNCVerseSource("Marvel", "dp", "marvel", 5181466391484419892L),
        CNCVerseSource("Star Wars", "dp", "starwars", 5181466391484419893L),
        CNCVerseSource("Pixar", "dp", "pixar", 5181466391484419894L),
    )
}

class CNCVerseSource(
    override val name: String,
    private val ott: String,
    private val studio: String,
    override val id: Long,
) : AniSource(),
    ConfigurableAnimeSource {

    override val baseUrl = BASE_URL
    override val lang = "all"
    override val supportsLatest = false
    override val hasRelatedAnime = true

    private val preferences by getPreferencesLazy()

    private val mobileHomeUrl: String
        get() = "$baseUrl/mobile/home?app=1"

    override val homePageUrl: String
        get() = mobileHomeUrl

    private val ottPath: String
        get() = when (ott) {
            "nf" -> ""
            "pv" -> "pv"
            else -> "hs"
        }

    private val posterPath: String
        get() = when (ott) {
            "nf" -> "poster/v"
            "pv" -> "pv/v"
            else -> "hs/v"
        }

    private fun posterUrl(id: String): String = "https://imgcdn.kim/$posterPath/$id.jpg"

    private fun apiUrl(file: String): HttpUrl {
        val path = if (ottPath.isEmpty()) "mobile/$file" else "mobile/$ottPath/$file"
        return "$baseUrl/$path".toHttpUrl().newBuilder()
            .addQueryParameter("t", (System.currentTimeMillis() / 1000).toString())
            .build()
    }

    /**
     * Cookie header for site requests: this source's own bypass cookie **plus** whatever the
     * app's cookie jar holds for the host — notably `cf_clearance` from [CloudflareInterceptor].
     */
    private fun siteCookieHeader(url: HttpUrl, cookieVal: String): String {
        val parts = mutableListOf<String>()
        if (cookieVal.isNotEmpty()) parts.add("$SESSION_COOKIE=$cookieVal")
        parts.add("ott=$ott")
        parts.add("hd=on")
        if (studio.isNotEmpty()) parts.add("studio=$studio")
        network.client.cookieJar.loadForRequest(url)
            .filter { cookie -> parts.none { it.startsWith("${cookie.name}=") } }
            .forEach { cookie -> parts.add("${cookie.name}=${cookie.value}") }
        return parts.joinToString("; ")
    }

    private fun mediaCookieHeader(url: HttpUrl): String {
        val parts = mutableListOf("hd=on")
        network.client.cookieJar.loadForRequest(url)
            .filter { cookie -> cookie.name != "hd" }
            .forEach { cookie -> parts.add("${cookie.name}=${cookie.value}") }
        return parts.joinToString("; ")
    }

    private fun Response.isVerificationWall(): Boolean {
        // Check path only so searches containing "verify" do not trigger a false positive.
        if (request.url.encodedPath.contains("verify")) return true
        val path = request.url.encodedPath
        val peek = try {
            peekBody(32768).string()
        } catch (_: Exception) {
            ""
        }
        return when {
            path.startsWith("/mobile/home") -> {
                !peek.contains("<title>Home - Android Mobile</title>", ignoreCase = true) &&
                    !peek.contains("tray-container") &&
                    !peek.contains("<article")
            }

            path.endsWith(".php") -> {
                header("Content-Type").orEmpty().contains("html", ignoreCase = true) ||
                    peek.trimStart().startsWith("<") ||
                    peek.contains("Invalid User", ignoreCase = true) ||
                    peek.contains(NO_SESSION_MARKER)
            }

            else -> false
        }
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = connectTimeout(60, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        // Prevent BridgeInterceptor from replacing our per-source Cookie header (ott/studio) with shared CookieJar cookies.
        .cookieJar(CookieJar.NO_COOKIES)
        .addInterceptor { chain ->
            val request = chain.request()
            if (!request.url.isSiteHost()) {
                return@addInterceptor chain.proceed(request)
            }

            val refererUrl = if (request.url.encodedPath.contains("/mobile/")) mobileHomeUrl else "$baseUrl/home"
            var cookieVal = getBypassCookie()
            var response = chain.proceed(
                request.newBuilder()
                    .header("Cookie", siteCookieHeader(request.url, cookieVal))
                    .header("Referer", refererUrl)
                    .build(),
            )

            if (response.isVerificationWall()) {
                response.close()
                clearBypassCookie()
                cookieVal = getBypassCookie(force = true)
                if (cookieVal.isEmpty()) {
                    throw IOException("NetMirror: Failed to acquire bypass cookie")
                }
                response = chain.proceed(
                    request.newBuilder()
                        .header("Cookie", siteCookieHeader(request.url, cookieVal))
                        .header("Referer", refererUrl)
                        .build(),
                )
                if (response.isVerificationWall()) {
                    response.close()
                    clearBypassCookie()
                    throw IOException("NetMirror: Ad verification wall not cleared after cookie refresh")
                }
            }
            response
        }
        .addInterceptor { chain ->
            val request = chain.request()
            val url = request.url.toString()
            if (url.contains(".m3u8") || url.contains(".vtt")) {
                val cookie = request.header("Cookie")
                    ?.takeIf { it.isNotEmpty() }
                    ?: mediaCookieHeader(request.url)
                return@addInterceptor chain.proceed(
                    request.newBuilder()
                        .header("Cookie", cookie)
                        .build(),
                )
            }
            chain.proceed(request)
        }
        .addInterceptor(CloudflareInterceptor(network.client, DEFAULT_USER_AGENT))

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7")
        .set("Accept-Language", "en-IN,en-US;q=0.9,en;q=0.8")
        .set("Cache-Control", "max-age=0")
        .set("Connection", "keep-alive")
        .set("Referer", mobileHomeUrl)
        .set("sec-ch-ua", "\"Not(A:Brand\";v=\"8\", \"Chromium\";v=\"144\", \"Android WebView\";v=\"144\"")
        .set("sec-ch-ua-mobile", "?0")
        .set("sec-ch-ua-platform", "\"Android\"")
        .set("Sec-Fetch-Dest", "document")
        .set("Sec-Fetch-Mode", "navigate")
        .set("Sec-Fetch-Site", "same-origin")
        .set("Sec-Fetch-User", "?1")
        .set("Upgrade-Insecure-Requests", "1")
        .set("User-Agent", DEFAULT_USER_AGENT)
        .set("X-Requested-With", APP_REQUESTED_WITH)

    private val playlistHeaders: Headers
        get() = headers.newBuilder()
            .set("Accept", "*/*")
            .set("Sec-Fetch-Dest", "empty")
            .set("Sec-Fetch-Mode", "cors")
            .set("X-Requested-With", "XMLHttpRequest")
            .removeAll("Sec-Fetch-User")
            .removeAll("Upgrade-Insecure-Requests")
            .build()

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val ids = siteRequest(mobileHomeUrl.toHttpUrl()).useAsJsoup()
            .select("#top10 [data-post], .tray-container article [data-post]")
            .map { it.attr("data-post") }
            .filter { it.isNotEmpty() }
            .distinct()
        val pageIds = ids.drop((page - 1) * POPULAR_PAGE_SIZE).take(POPULAR_PAGE_SIZE)
        return AnimesPage(fetchAnimes(pageIds.map { it to "" }), ids.size > page * POPULAR_PAGE_SIZE)
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = apiUrl("search.php").newBuilder()
            .addQueryParameter("s", query)
            .build()
        val animes = siteJson<SearchResponse>(url).searchResult.mapNotNull { item ->
            val title = item.t?.trim()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            if (item.id.isEmpty()) return@mapNotNull null
            SAnime.create().apply {
                this.url = item.id
                this.title = title
                thumbnail_url = posterUrl(item.id)
            }
        }
        return AnimesPage(animes, false)
    }

    // =========================== Anime Details ============================

    override fun getAnimeUrl(anime: SAnime): String = mobileHomeUrl

    override fun getEpisodeUrl(episode: SEpisode): String = mobileHomeUrl

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val post = fetchPost(anime.url)
        return SAnimeUpdate(
            anime = if (fetchDetails) post.toSAnime(anime, posterUrl(anime.url)) else anime,
            episodes = if (fetchEpisodes) fetchEpisodes(anime.url, post) else episodes,
        )
    }

    private fun postUrl(id: String): HttpUrl = apiUrl("post.php").newBuilder()
        .addQueryParameter("id", id)
        .build()

    private suspend fun fetchPost(id: String): PostResponse = siteJson(postUrl(id))

    // ============================ Related Anime ===========================

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val suggestions = fetchPost(anime.url).suggest.orEmpty()
            .mapNotNull { suggest ->
                val id = suggest.id?.trim()?.takeIf { it.isNotEmpty() && it != anime.url } ?: return@mapNotNull null
                id to suggest.title?.trim().orEmpty()
            }
            .distinctBy { it.first }
            .take(12)
        if (suggestions.isEmpty()) return emptyList()

        val animes = fetchAnimes(suggestions)
        return if (animes.isEmpty()) emptyList() else listOf(Related("More Like This", animes))
    }

    private suspend fun fetchAnimes(items: List<Pair<String, String>>): List<SAnime> = coroutineScope {
        val permits = Semaphore(TITLE_REQUESTS)
        items.map { (id, knownTitle) ->
            async {
                val title = knownTitle.ifEmpty {
                    permits.withPermit { attempt("") { fetchPost(id).title?.trim().orEmpty() } }
                }
                if (title.isEmpty()) return@async null
                SAnime.create().apply {
                    url = id
                    this.title = title
                    thumbnail_url = posterUrl(id)
                }
            }
        }.awaitAll().filterNotNull()
    }

    // ============================== Episodes ==============================

    private suspend fun fetchEpisodes(id: String, post: PostResponse): List<SEpisode> {
        val firstPage = post.episodes.orEmpty().filterNotNull()
        if (firstPage.isEmpty()) {
            return listOf(
                SEpisode.create().apply {
                    url = id
                    name = "Movie"
                    episode_number = 1f
                },
            )
        }

        val earlierSeasons = coroutineScope {
            post.season.orEmpty().dropLast(1).map { season ->
                async { fetchSeasonEpisodes(id, season.id, 1) }
            }.awaitAll().flatten()
        }
        val lastSeason = firstPage.map { it.toSEpisode() } +
            post.nextPageSeason.takeIf { post.nextPageShow == 1 && !it.isNullOrEmpty() }
                ?.let { fetchSeasonEpisodes(id, it, 2) }
                .orEmpty()
        return (earlierSeasons + lastSeason).reversed()
    }

    private suspend fun fetchSeasonEpisodes(seriesId: String, seasonId: String, firstPage: Int): List<SEpisode> {
        val episodes = mutableListOf<SEpisode>()
        val seenIds = mutableSetOf<String>()
        var page = firstPage
        while (true) {
            val url = apiUrl("episodes.php").newBuilder()
                .addQueryParameter("s", seasonId)
                .addQueryParameter("series", seriesId)
                .addQueryParameter("page", page.toString())
                .build()
            val response = siteJson<EpisodesResponse>(url)
            val pageEpisodes = response.episodes?.filterNotNull()
            // Stops on an empty page or when the site repeats an earlier page.
            if (pageEpisodes.isNullOrEmpty() || !seenIds.add(pageEpisodes.first().id)) break
            pageEpisodes.mapTo(episodes) { it.toSEpisode() }
            if (response.nextPageShow != 1) break
            page++
        }
        return episodes
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(hosterUrl = episode.url, hosterName = "NetMirror", videoList = fetchVideos(episode.url)),
    )

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = fetchVideos(hoster.hosterUrl)

    private suspend fun fetchVideos(episodeId: String): List<Video> {
        // NewTV is primary because ::db::99 cookies from verify.php trigger 10-minute decoys on /mobile/playlist.php.
        val newTvVideos = withContext(Dispatchers.IO) { fetchNewTvVideos(episodeId) }
        if (newTvVideos.isNotEmpty()) return newTvVideos

        val playlist = fetchPlaylist(episodeId) ?: return emptyList()
        val sources = playlist.flatMap { it.sources.orEmpty() }
            .mapNotNull { source ->
                val url = source.file?.fixUrl()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                source.label.orEmpty() to url
            }
            .distinctBy { it.second }
        if (sources.isEmpty()) return emptyList()

        val tracks = playlist.flatMap { it.tracks.orEmpty() }
        val subtitles = tracks
            .filter { it.kind.equals("captions", true) }
            .mapNotNull { track ->
                val url = track.file?.fixUrl()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                Track(url, track.label?.takeIf { it.isNotEmpty() } ?: "Subtitle")
            }
            .distinctBy { it.url }
        val internalData = tracks.thumbnailsUrl()?.let { "$THUMBNAILS_PREFIX$it" }.orEmpty()

        val playlistUtils = PlaylistUtils(client, headers)
        val baseMediaHeaders = playlistUtils.generateMasterHeaders(headers, mobileHomeUrl).newBuilder()
            .set("Accept", "*/*")
            .set("Referer", mobileHomeUrl)
            .set("User-Agent", DEFAULT_USER_AGENT)
            .set("X-Requested-With", APP_REQUESTED_WITH)
            .set("Cookie", "hd=on")
            .build()
        val siteMediaHeaders = baseMediaHeaders.newBuilder().set("Cookie", mediaCookie()).build()

        fun mediaHeaders(url: String) = if (url.toHttpUrlOrNull()?.isSiteHost() == true) siteMediaHeaders else baseMediaHeaders

        val seen = mutableSetOf<String>()
        return sources.flatMap { (label, sourceUrl) ->
            val quality = QUALITY_PARAM_REGEX.find(sourceUrl)?.groupValues?.get(1)?.takeIf { it.isNotEmpty() }
            val fallbackName = quality ?: label.ifEmpty { "Video" }
            attempt(emptyList()) {
                withContext(Dispatchers.IO) {
                    playlistUtils.extractFromHls(
                        playlistUrl = sourceUrl,
                        referer = mobileHomeUrl,
                        masterHeadersGen = { _, _ -> mediaHeaders(sourceUrl) },
                        videoHeadersGen = { _, _, videoUrl -> mediaHeaders(videoUrl) },
                        videoNameGen = { if (it == "Video") fallbackName else it },
                        subtitleList = subtitles,
                    )
                }
            }.ifEmpty {
                listOf(Video(videoUrl = sourceUrl, videoTitle = fallbackName, headers = mediaHeaders(sourceUrl), subtitleTracks = subtitles))
            }
        }
            .filter { !it.videoUrl.isDecoy() && seen.add(IN_PARAM_REGEX.replace(it.videoUrl, "")) }
            .map { video ->
                Video(
                    videoUrl = video.videoUrl,
                    videoTitle = video.videoTitle,
                    resolution = video.videoTitle.resolution(),
                    headers = video.headers,
                    subtitleTracks = video.subtitleTracks,
                    audioTracks = video.audioTracks,
                    internalData = internalData,
                )
            }
    }

    private fun playlistUrl(episodeId: String): HttpUrl = apiUrl("playlist.php").newBuilder()
        .addQueryParameter("id", episodeId)
        .build()

    private suspend fun fetchPlaylist(episodeId: String): List<PlaylistItem>? {
        val response = siteRequest(playlistUrl(episodeId), playlistHeaders)
        return attempt(null) { response.parseAs<List<PlaylistItem>>(json) }?.takeIf { it.isNotEmpty() }
    }

    private fun fetchNewTvVideos(episodeId: String): List<Video> {
        if (episodeId.isBlank()) return emptyList()
        return try {
            val apiBase = resolveNewTvApiBase()
            var userToken = getNewTvUserToken(apiBase, forceRefresh = false)
            if (userToken.isEmpty()) return emptyList()

            val newTvOtt = if (ott == "dp") "hs" else ott
            var playerData = fetchNewTvPlayer(apiBase, episodeId, newTvOtt, userToken)
            if (playerData == null) {
                userToken = getNewTvUserToken(apiBase, forceRefresh = true)
                if (userToken.isNotEmpty()) {
                    playerData = fetchNewTvPlayer(apiBase, episodeId, newTvOtt, userToken)
                }
            }
            val videoLink = playerData?.first?.takeIf { it.isNotBlank() && !it.isDecoy() } ?: return emptyList()
            val effectiveReferer = playerData.second.ifBlank { BASE_URL }
            val newTvHeaders = Headers.Builder()
                .set("Accept", "*/*")
                .set("Referer", effectiveReferer)
                .set("Origin", effectiveReferer.trimEnd('/'))
                .set("User-Agent", NEWTV_PLAYER_USER_AGENT)
                .build()

            val playlistUtils = PlaylistUtils(network.client, newTvHeaders)
            val masterHeadersGen: (Headers, String) -> Headers = { baseHeaders, _ ->
                baseHeaders.newBuilder()
                    .set("Accept", "*/*")
                    .set("Referer", effectiveReferer)
                    .set("Origin", effectiveReferer.trimEnd('/'))
                    .set("User-Agent", NEWTV_PLAYER_USER_AGENT)
                    .set("X-Requested-With", NEWTV_REQUESTED_WITH)
                    .build()
            }
            val videoHeadersGen: (Headers, String, String) -> Headers = { baseHeaders, _, _ ->
                baseHeaders.newBuilder()
                    .set("Accept", "*/*")
                    .set("Referer", effectiveReferer)
                    .set("Origin", effectiveReferer.trimEnd('/'))
                    .set("User-Agent", NEWTV_PLAYER_USER_AGENT)
                    .build()
            }

            val extracted = attempt(emptyList()) {
                playlistUtils.extractFromHls(
                    playlistUrl = videoLink,
                    referer = effectiveReferer,
                    masterHeadersGen = masterHeadersGen,
                    videoHeadersGen = videoHeadersGen,
                )
            }

            val epInternalData = "$EPISODE_PREFIX$episodeId"
            val normalized = extracted
                .filterNot { it.videoUrl.isDecoy() }
                .map { video ->
                    val vttSubtitles = video.subtitleTracks
                        .map { track ->
                            val normalizedUrl = if (track.url.contains("subscdn.top/subs/") && track.url.endsWith(".m3u8")) {
                                track.url.removeSuffix(".m3u8") + ".vtt"
                            } else {
                                track.url
                            }
                            Track(normalizedUrl, track.lang)
                        }
                        .distinctBy { it.url }

                    Video(
                        videoUrl = video.videoUrl,
                        videoTitle = video.videoTitle,
                        resolution = video.videoTitle.resolution(),
                        headers = video.headers,
                        subtitleTracks = vttSubtitles,
                        audioTracks = video.audioTracks,
                        internalData = epInternalData,
                    )
                }

            normalized.ifEmpty {
                listOf(
                    Video(
                        videoUrl = videoLink,
                        videoTitle = "Auto",
                        headers = newTvHeaders,
                        internalData = epInternalData,
                    ),
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun fetchNewTvPlayer(
        apiBase: String,
        episodeId: String,
        ottHeader: String,
        userToken: String,
    ): Pair<String, String>? {
        val req = Request.Builder()
            .url("$apiBase/newtv/player.php?id=$episodeId")
            .header("Accept", "application/json, text/plain, */*")
            .header("Cache-Control", "no-cache, no-store, must-revalidate")
            .header("Expires", "0")
            .header("Ott", ottHeader)
            .header("Pragma", "no-cache")
            .header("User-Agent", NEWTV_PLAYER_USER_AGENT)
            .header("Usertoken", userToken)
            .header("X-Requested-With", NEWTV_REQUESTED_WITH)
            .build()
        return newTvClient.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) return@use null
            val data = resp.parseAs<NewTvPlayerResponse>(json)
            val streamUrl = data.video_link?.replace("\\", "")?.trim()?.takeIf { it.isNotBlank() } ?: return@use null
            streamUrl to data.referer?.replace("\\", "")?.trim().orEmpty()
        }
    }

    private fun mediaCookie(): String {
        val parts = mutableListOf<String>()
        val cookieVal = getBypassCookie()
        if (cookieVal.isNotEmpty()) parts.add("$SESSION_COOKIE=$cookieVal")
        parts.add("ott=$ott")
        parts.add("hd=on")
        if (studio.isNotEmpty()) parts.add("studio=$studio")
        return parts.joinToString("; ")
    }

    override suspend fun fetchVideoThumbnails(video: Video): VideoThumbnails? {
        val internal = video.internalData
        val vttUrl = when {
            internal.startsWith(THUMBNAILS_PREFIX) -> internal.removePrefix(THUMBNAILS_PREFIX)

            internal.startsWith(EPISODE_PREFIX) -> {
                val epId = internal.removePrefix(EPISODE_PREFIX)
                attempt(null) { fetchPlaylist(epId) }
                    ?.flatMap { it.tracks.orEmpty() }
                    ?.thumbnailsUrl()
            }

            else -> null
        }?.toHttpUrlOrNull() ?: return null
        val vttHeaders = headers.newBuilder().set("Cookie", "hd=on").build()
        return attempt(null) { VideoThumbnails.fromVtt(client.get(vttUrl, vttHeaders)) }
    }

    private fun List<PlaylistTrack>.thumbnailsUrl(): String? = firstOrNull { it.kind.equals("thumbnails", true) }
        ?.file?.fixUrl()?.takeIf { it.isNotEmpty() }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        return sortedBy { !it.videoTitle.contains(quality) }
    }

    // ============================== Preferences ===========================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred Quality",
            summary = "%s",
            entries = QUALITIES,
            entryValues = QUALITIES,
        )
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList()

    // ============================== Utilities =============================

    private suspend fun siteRequest(url: HttpUrl, headers: Headers = this.headers): Response {
        val response = client.get(url, headers, CacheControl.FORCE_NETWORK, ensureSuccess = false)
        if (response.isVerificationWall()) {
            response.close()
            throw IOException("NetMirror: Ad verification wall not cleared")
        }
        return response
    }

    private suspend inline fun <reified T> siteJson(url: HttpUrl): T {
        val response = siteRequest(url)
        if (!response.isSuccessful) {
            response.close()
            throw IOException("HTTP error ${response.code}")
        }
        return response.parseAs(json)
    }

    private fun String.fixUrl(): String {
        val url = replace("\\", "")
        return when {
            url.isEmpty() || url.startsWith("http") -> url
            url.startsWith("//") -> "https:$url"
            else -> baseUrl.toHttpUrl().resolve(url)?.toString().orEmpty()
        }
    }

    private fun HttpUrl.isSiteHost(): Boolean {
        val siteHost = baseUrl.toHttpUrl().host
        return host == siteHost || host == "net52.cc" || host == "net11.cc" || host.endsWith(".$siteHost")
    }

    private fun String.isDecoy() = contains(NO_SESSION_MARKER) || contains("/files/220884/")

    private fun String.resolution() = RESOLUTION_REGEX.find(this)?.groupValues?.get(1)?.toIntOrNull()

    companion object {
        private val ADDHASH_REGEX = Regex("""data-addhash="([^"]+)"""")
        private val QURY_REGEX = Regex("""(?:var\s+)?Qury\s*=\s*["']([^"']+)["']""")
        private val VSITE_REGEX = Regex("""(?:var\s+)?Vsite2\s*=\s*["']([^"']+)["']""")
        private val MSITE_REGEX = Regex("""var\s+Msite\s*=\s*([^;]+);""")
        private val MSITE_VSITE_REGEX = Regex("""\s*\+?\s*Vsite2\s*\+?\s*""")
        private val QUALITY_PARAM_REGEX = Regex("""[?&]q=([^&]+)""")
        private val RESOLUTION_REGEX = Regex("""(\d{3,4})p""")
        private val IN_PARAM_REGEX = Regex("""[?&]in=[^&]*""")

        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 12; RMX2117 Build/SP1A.210812.016; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/147.0.7727.55 Mobile Safari/537.36 /OS.Gatu v3.0"
        private const val APP_REQUESTED_WITH = "app.netmirror.netmirrornew"
        private const val BASE_URL = "https://net89.cc"
        private const val NEWTV_OTP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:136.0) Gecko/20100101 Firefox/136.0 /OS.Gatu v1.0"
        private const val NEWTV_PLAYER_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:136.0) Gecko/20100101 Firefox/136.0 /OS.GatuNewTV v1.0"
        private const val NEWTV_REQUESTED_WITH = "NetmirrorNewTV v1.0"
        private const val NEWTV_DEFAULT_API_BASE = "https://tv.imgcdn.kim"

        private const val SESSION_COOKIE = "t_hash_t"
        private const val NO_SESSION_MARKER = "in=unknown::"
        private const val THUMBNAILS_PREFIX = "thumbs:"
        private const val EPISODE_PREFIX = "ep:"
        private const val POPULAR_PAGE_SIZE = 20
        private const val TITLE_REQUESTS = 5

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val QUALITIES = listOf("1080p", "720p", "480p", "360p")

        private val json = Json(jsonInstance) { isLenient = true }

        private val NEWTV_DOMAINS_B64 = listOf(
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy54eXo=",
            "aHR0cHM6Ly9tb2JpbGVkZXRlY3RzLmNvbQ==",
            "aHR0cHM6Ly9tb2JpbGVkZXRlY3QuYXBw",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LmFydA==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LmNj",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LmNsaWNr",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0Lmluaw==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LmxpdmU=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LnBybw==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LnNob3A=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LnNpdGU=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LnNwYWNl",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LnN0b3Jl",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0LnZpcA==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0Lndpa2k=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0Lnh5eg==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5hcnQ=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5jYw==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5pbmZv",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5pbms=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5saXZl",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5wcm8=",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy5zdG9yZQ==",
            "aHR0cHM6Ly9tb2JpZGV0ZWN0cy50b3A=",
        )

        private val sharedPreferences: SharedPreferences by lazy {
            Injekt.get<Application>().getSharedPreferences("cncverse_shared_prefs", 0)
        }

        private val newTvClient: OkHttpClient by lazy {
            Injekt.get<NetworkHelper>().client.newBuilder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()
        }

        private var cookieValue = ""
        private var cookieTimestamp = 0L
        private var newTvApiBase = ""
        private var newTvUserToken = ""
        private var newTvTokenTimestamp = 0L

        private fun saveBypassCookie(cookie: String) {
            cookieValue = cookie
            cookieTimestamp = System.currentTimeMillis()
            sharedPreferences.edit()
                .putString("nf_cookie", cookie)
                .putLong("nf_cookie_timestamp", cookieTimestamp)
                .apply()
        }

        private fun extractCookieFromHeaders(headers: List<String>): String {
            for (header in headers) {
                if (header.contains("t_hash_t=")) {
                    val value = header.substringAfter("t_hash_t=").substringBefore(";").trim()
                    if (value.isNotEmpty()) return value
                }
            }
            return ""
        }

        /**
         * Primary bypass: posts a synthetic `g-recaptcha-response` UUID to `/verify.php` with
         * `net22.cc` origin/referer and `followRedirects=false` to obtain a 72-hour `t_hash_t` cookie.
         */
        private fun acquireVerifyPhpCookie(bypassClient: OkHttpClient): String {
            val noRedirectClient = bypassClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build()

            val formBody = FormBody.Builder()
                .add("g-recaptcha-response", UUID.randomUUID().toString())
                .build()

            var verifyUrl = "$BASE_URL/verify.php"
            repeat(3) {
                val request = Request.Builder()
                    .url(verifyUrl)
                    .post(formBody)
                    .header(
                        "Accept",
                        "text/html,application/xhtml+xml,application/xml;q=0.9,image/avif,image/webp,image/apng,*/*;q=0.8,application/signed-exchange;v=b3;q=0.7",
                    )
                    .header("Accept-Language", "en-US,en;q=0.9")
                    .header("Cache-Control", "max-age=0")
                    .header("Connection", "keep-alive")
                    .header("Origin", "https://net22.cc")
                    .header("Referer", "https://net22.cc/verify2")
                    .header("sec-ch-ua", "\"Google Chrome\";v=\"147\", \"Not.A/Brand\";v=\"8\", \"Chromium\";v=\"147\"")
                    .header("sec-ch-ua-mobile", "?0")
                    .header("sec-ch-ua-platform", "\"Windows\"")
                    .header("Sec-Fetch-Dest", "document")
                    .header("Sec-Fetch-Mode", "navigate")
                    .header("Sec-Fetch-Site", "same-origin")
                    .header("Sec-Fetch-User", "?1")
                    .header("Upgrade-Insecure-Requests", "1")
                    .header("User-Agent", DEFAULT_USER_AGENT)
                    .build()

                val (cookie, redirectLocation) = noRedirectClient.newCall(request).execute().use { resp ->
                    val fromHeaders = extractCookieFromHeaders(resp.headers.values("Set-Cookie"))
                    val fromJar = if (fromHeaders.isNotEmpty()) {
                        fromHeaders
                    } else {
                        noRedirectClient.cookieJar.loadForRequest(request.url)
                            .firstOrNull { it.name == SESSION_COOKIE }
                            ?.value
                            .orEmpty()
                    }
                    val location = resp.header("Location")?.takeIf {
                        resp.code in 300..399 && it.contains("verify.php")
                    }
                    fromJar to location
                }
                if (cookie.isNotEmpty()) return cookie
                if (redirectLocation.isNullOrEmpty()) return ""
                verifyUrl = redirectLocation
            }
            return ""
        }

        /**
         * Fallback bypass: scrapes `data-addhash`, pings the discovered ad server, and polls
         * `/mobile/verify2.php`.
         */
        private fun acquireVerify2Cookie(bypassClient: OkHttpClient): String {
            val homeRequest = Request.Builder()
                .url("$BASE_URL/mobile/home?app=1")
                .header("User-Agent", DEFAULT_USER_AGENT)
                .header("X-Requested-With", APP_REQUESTED_WITH)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .build()

            val homeHtml = bypassClient.newCall(homeRequest).execute().use { it.body.string() }
            val addhash = ADDHASH_REGEX.find(homeHtml)?.groupValues?.get(1).orEmpty()
            if (addhash.isEmpty()) return ""
            val qury = QURY_REGEX.find(homeHtml)?.groupValues?.get(1) ?: "ffr455"
            val vsite = VSITE_REGEX.find(homeHtml)?.groupValues?.get(1) ?: "userver"
            val msiteBase = MSITE_REGEX.find(homeHtml)?.groupValues?.get(1)
                ?.let { raw -> MSITE_VSITE_REGEX.replace(raw, vsite).replace("\"", "").replace("'", "").trim() }
                ?.takeIf { it.startsWith("http") }
                ?: "https://$vsite.net52.cc/"

            try {
                val pingClient = bypassClient.newBuilder()
                    .connectTimeout(5, TimeUnit.SECONDS)
                    .readTimeout(5, TimeUnit.SECONDS)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build()
                val pingUrl = "$msiteBase?$qury=$addhash&a=y&t=${Math.random()}"
                val pingRequest = Request.Builder()
                    .url(pingUrl)
                    .header("User-Agent", DEFAULT_USER_AGENT)
                    .header("X-Requested-With", APP_REQUESTED_WITH)
                    .header("Referer", "$BASE_URL/mobile/home?app=1")
                    .build()
                pingClient.newCall(pingRequest).execute().close()
            } catch (_: Exception) {
            }

            val formBody = FormBody.Builder()
                .addEncoded("verify", addhash)
                .build()

            val pollClient = bypassClient.newBuilder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .build()

            for (attempt in 1..6) {
                SystemClock.sleep(if (attempt == 1) 2500L else 3000L)

                val verifyRequest = Request.Builder()
                    .url("$BASE_URL/mobile/verify2.php")
                    .post(formBody)
                    .header("User-Agent", DEFAULT_USER_AGENT)
                    .header("X-Requested-With", "XMLHttpRequest")
                    .header("Referer", "$BASE_URL/mobile/home?app=1")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .build()

                val (bodyStr, setCookieHeaders) = try {
                    pollClient.newCall(verifyRequest).execute().use { resp ->
                        resp.body.string() to resp.headers.values("Set-Cookie")
                    }
                } catch (_: Exception) {
                    "" to emptyList<String>()
                }

                if (bodyStr.contains("\"statusup\":\"All Done\"") || bodyStr.contains("All Done")) {
                    val cookie = extractCookieFromHeaders(setCookieHeaders).ifEmpty {
                        pollClient.cookieJar.loadForRequest(verifyRequest.url)
                            .firstOrNull { it.name == SESSION_COOKIE }
                            ?.value
                            .orEmpty()
                    }
                    if (cookie.isNotEmpty()) return cookie
                }
            }
            return ""
        }

        @Synchronized
        private fun getBypassCookie(force: Boolean = false): String {
            val now = System.currentTimeMillis()
            val savedCookie = if (force) null else sharedPreferences.getString("nf_cookie", null)
            val savedTimestamp = if (force) 0L else sharedPreferences.getLong("nf_cookie_timestamp", 0L)

            if (!savedCookie.isNullOrEmpty() && (savedCookie.contains("::") || savedCookie.contains("%3A%3A")) && now - savedTimestamp < 43_200_000L) {
                cookieValue = savedCookie
                cookieTimestamp = savedTimestamp
                return savedCookie
            }

            try {
                val network = Injekt.get<NetworkHelper>()
                val bypassClient = network.client.newBuilder()
                    .addInterceptor(CloudflareInterceptor(network.client, DEFAULT_USER_AGENT))
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .readTimeout(30, TimeUnit.SECONDS)
                    .followRedirects(true)
                    .followSslRedirects(true)
                    .build()

                val verifyPhpCookie = try {
                    acquireVerifyPhpCookie(bypassClient)
                } catch (_: Exception) {
                    ""
                }
                if (verifyPhpCookie.isNotEmpty()) {
                    saveBypassCookie(verifyPhpCookie)
                    return verifyPhpCookie
                }

                val verify2Cookie = acquireVerify2Cookie(bypassClient)
                if (verify2Cookie.isNotEmpty()) {
                    saveBypassCookie(verify2Cookie)
                    return verify2Cookie
                }
            } catch (_: Exception) {
            }

            return cookieValue
        }

        @Synchronized
        private fun clearBypassCookie() {
            cookieValue = ""
            cookieTimestamp = 0L
            sharedPreferences.edit()
                .remove("nf_cookie")
                .remove("nf_cookie_timestamp")
                .apply()
        }

        @Synchronized
        private fun resolveNewTvApiBase(): String {
            if (newTvApiBase.isNotBlank()) return newTvApiBase
            val now = System.currentTimeMillis()
            val savedBase = sharedPreferences.getString("newtv_api_base", null)
            val savedTs = sharedPreferences.getLong("newtv_api_base_ts", 0L)
            if (!savedBase.isNullOrBlank() && now - savedTs < 43_200_000L) {
                newTvApiBase = savedBase
                return savedBase
            }

            for (domainB64 in NEWTV_DOMAINS_B64) {
                val domain = decodeBase64(domainB64).trimEnd('/')
                if (domain.isEmpty()) continue
                try {
                    val req = Request.Builder()
                        .url("$domain/checknewtv.php")
                        .header("Accept", "application/json, text/plain, */*")
                        .header("Cache-Control", "no-cache, no-store, must-revalidate")
                        .header("Pragma", "no-cache")
                        .header("Expires", "0")
                        .header("User-Agent", NEWTV_PLAYER_USER_AGENT)
                        .header("X-Requested-With", NEWTV_REQUESTED_WITH)
                        .build()
                    newTvClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) return@use
                        val tokenHash = resp.parseAs<NewTvCheckResponse>(json).token_hash.orEmpty()
                        if (tokenHash.isNotBlank()) {
                            val resolved = decodeBase64(tokenHash).trimEnd('/')
                            if (resolved.startsWith("http")) {
                                newTvApiBase = resolved
                                sharedPreferences.edit()
                                    .putString("newtv_api_base", resolved)
                                    .putLong("newtv_api_base_ts", System.currentTimeMillis())
                                    .apply()
                                return resolved
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
            return NEWTV_DEFAULT_API_BASE
        }

        @Synchronized
        private fun getNewTvUserToken(apiBase: String, forceRefresh: Boolean): String {
            val now = System.currentTimeMillis()
            if (!forceRefresh && newTvUserToken.isNotEmpty() && now - newTvTokenTimestamp < 3_600_000L) {
                return newTvUserToken
            }
            return try {
                val req = Request.Builder()
                    .url("$apiBase/newtv/otp.php")
                    .header("accept", "application/json, text/plain, */*")
                    .header("cache-control", "no-cache, no-store, must-revalidate")
                    .header("expires", "0")
                    .header("otp", "111111")
                    .header("pragma", "no-cache")
                    .header("user-agent", NEWTV_OTP_USER_AGENT)
                    .build()
                newTvClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@use ""
                    val token = resp.parseAs<NewTvOtpResponse>(json).usertoken.orEmpty()
                    if (token.isNotEmpty()) {
                        newTvUserToken = token
                        newTvTokenTimestamp = System.currentTimeMillis()
                    }
                    token
                }
            } catch (_: Exception) {
                ""
            }
        }

        private fun decodeBase64(value: String): String = try {
            String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8)
        } catch (_: Exception) {
            ""
        }
    }
}

/** Runs [block], returning [default] on any failure other than coroutine cancellation. */
private inline fun <T> attempt(default: T, block: () -> T): T = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    default
}
