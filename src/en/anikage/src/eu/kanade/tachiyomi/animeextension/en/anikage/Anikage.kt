package eu.kanade.tachiyomi.animeextension.en.anikage

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.preference.PreferenceScreen
import aniyomi.lib.m3u8server.M3u8ServerManager
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.ThumbnailInfo
import eu.kanade.tachiyomi.animesource.model.TileInfo
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.lib.universalextractor.UniversalExtractor
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.interceptor.rateLimit
import keiyoushi.annotation.AnimiruOnly
import keiyoushi.network.get
import keiyoushi.source.model.VideoThumbnails
import keiyoushi.utils.Source
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import kotlin.time.Duration.Companion.seconds

class Anikage : Source() {

    override val name = "Anikage"

    override val baseUrl = "https://anikage.cc"

    private val apiUrl = "$baseUrl/api/media"

    override val lang = "en"

    override val supportsLatest = true

    override val client: OkHttpClient by lazy {
        network.client.newBuilder()
            .rateLimit(permits = 4, period = 1.seconds)
            .build()
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Referer", "$baseUrl/")

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    private val m3u8Server by lazy { M3u8ServerManager(client) }

    private val universalExtractor by lazy { UniversalExtractor(client) }

    private var cachedProxyUrl: String? = null

    private fun getProxyUrl(): String {
        cachedProxyUrl?.let { return it }
        val found = runCatching {
            val html = client.newCall(GET(baseUrl, headers)).execute().body.string()
            PROXY_URL_REGEX.find(html)?.groupValues?.get(1)?.trimEnd('/')
        }.getOrNull()
        val url = found?.takeIf { it.isNotBlank() } ?: DEFAULT_PROXY_URL
        cachedProxyUrl = url
        return url
    }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = browse(page, sort = "popularity")

    // ============================== Latest ================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = browse(page, sort = "updated")

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val sort = filters.filterIsInstance<Filters.SortFilter>().firstOrNull()?.toUriPart()
            ?.takeIf { it.isNotEmpty() } ?: if (query.isBlank()) "popularity" else "score"
        val format = filters.filterIsInstance<Filters.FormatFilter>().firstOrNull()?.toUriPart().orEmpty()
        val status = filters.filterIsInstance<Filters.StatusFilter>().firstOrNull()?.toUriPart().orEmpty()
        val season = filters.filterIsInstance<Filters.SeasonFilter>().firstOrNull()?.toUriPart().orEmpty()
        val year = filters.filterIsInstance<Filters.YearFilter>().firstOrNull()?.state?.trim().orEmpty()
        val genres = filters.filterIsInstance<Filters.GenreFilter>().firstOrNull()?.getIncluded().orEmpty()

        return browse(
            page = page,
            sort = sort,
            query = query,
            format = format,
            status = status,
            season = season,
            year = year,
            genres = genres,
        )
    }

    override fun getFilterList(): AnimeFilterList = Filters.build()

    private suspend fun browse(
        page: Int,
        sort: String,
        query: String = "",
        format: String = "",
        status: String = "",
        season: String = "",
        year: String = "",
        genres: List<String> = emptyList(),
    ): AnimesPage {
        val showAdult = preferences.getBoolean(PREF_ADULT_KEY, false)
        val url = "$apiUrl/anime/browse".toHttpUrl().newBuilder().apply {
            if (query.isNotBlank()) addQueryParameter("q", query)
            addQueryParameter("sort", sort)
            addQueryParameter("page", page.toString())
            addQueryParameter("limit", "25")
            addQueryParameter("adult", showAdult.toString())
            if (format.isNotEmpty()) addQueryParameter("format", format)
            if (status.isNotEmpty()) addQueryParameter("status", status)
            if (season.isNotEmpty()) addQueryParameter("season", season)
            if (year.isNotEmpty()) {
                addQueryParameter("yearMin", year)
                addQueryParameter("yearMax", year)
            }
            if (genres.isNotEmpty()) addQueryParameter("genres", genres.joinToString(","))
        }.build()

        val response = client.newCall(GET(url, headers)).execute()
        val dto = response.parseAs<BrowseResponseDto>()
        val animes = dto.data.map { it.toSAnime() }
        return AnimesPage(animes, dto.hasNext)
    }

    // =========================== Anime Details ============================

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val slug = extractSlug(anime.url)
        val response = client.newCall(GET("$apiUrl/anime/$slug", headers)).execute()
        val dto = response.parseAs<DetailsResponseDto>()
        return (dto.anime ?: AnimeItemDto(slug = slug)).toSAnime().apply {
            initialized = true
        }
    }

    // =========================== Related Anime ============================

    override fun relatedAnimeListRequest(anime: SAnime): Request {
        val slug = extractSlug(anime.url)
        return GET("$apiUrl/anime/$slug", headers)
    }

    override fun relatedAnimeListParse(response: Response): List<SAnime> {
        val dto = response.parseAs<DetailsResponseDto>()
        val currentSlug = dto.anime?.slug
        val seen = mutableSetOf<String>()
        if (!currentSlug.isNullOrBlank()) seen.add(currentSlug)

        return dto.anime?.relations.orEmpty().mapNotNull { rel ->
            val relSlug = rel.slug?.takeIf { it.isNotBlank() && seen.add(it) } ?: return@mapNotNull null
            val relTitle = rel.title?.best()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            SAnime.create().apply {
                title = relTitle
                url = relSlug
                thumbnail_url = rel.coverImage ?: rel.bannerImage
                fetch_type = FetchType.Episodes
            }
        }
    }

    // ============================== Episodes ==============================

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val slug = extractSlug(anime.url)
        val response = client.newCall(GET("$apiUrl/anime/$slug/episodes", headers)).execute()
        val episodes = response.parseAs<List<EpisodeDto>>()
        return episodes
            .map { it.toSEpisode(slug) }
            .sortedByDescending { it.episode_number }
    }

    // ============================ Video Links =============================

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val (slug, epNum) = parseEpisodeUrl(episode.url)

        val serverData = client.newCall(
            GET("$apiUrl/anime/$slug/episodes/$epNum/servers", headers),
        ).execute().parseAs<ServersResponseDto>()

        val preferredServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT
        val excludedServers = preferences.getStringSet(PREF_EXCLUDE_SERVERS_KEY, emptySet()) ?: emptySet()
        val excludedLower = excludedServers.map { it.lowercase() }.toSet()

        val filteredServers = serverData.servers.filter { server ->
            val id = server.id ?: return@filter false
            val name = id.replaceFirstChar { it.uppercase() }
            id.lowercase() !in excludedLower && name.lowercase() !in excludedLower
        }.ifEmpty { serverData.servers }

        return filteredServers.mapNotNull { server ->
            val serverId = server.id ?: return@mapNotNull null
            Hoster(
                hosterName = serverId.replaceFirstChar { it.uppercase() },
                hosterUrl = json.encodeToString(
                    HosterData(
                        slug = slug,
                        epNum = epNum,
                        serverId = serverId,
                        subTypes = server.subTypes,
                    ),
                ),
            )
        }.sortedWith(
            compareByDescending { it.hosterName.equals(preferredServer, ignoreCase = true) },
        )
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val excludedServers = preferences.getStringSet(PREF_EXCLUDE_SERVERS_KEY, emptySet()) ?: emptySet()
        if (hoster.hosterName.lowercase() in excludedServers.map { it.lowercase() }) {
            return emptyList()
        }

        val hosterData = runCatching { hoster.hosterUrl.parseAs<HosterData>(json) }.getOrNull()
        if (hosterData != null) {
            return resolveHosterVideos(hoster.hosterName, hosterData).sortVideos()
        }
        val entries = runCatching { hoster.hosterUrl.parseAs<List<StreamEntry>>(json) }.getOrNull()
        if (entries != null) {
            return entries
                .flatMap { entry -> runCatching { resolveEntry(hoster.hosterName, entry) }.getOrDefault(emptyList()) }
                .distinctBy { it.videoUrl }
                .sortVideos()
        }
        return emptyList()
    }

    private suspend fun resolveHosterVideos(providerLabel: String, hosterData: HosterData): List<Video> {
        val proxyBase = getProxyUrl()
        val subTypes = hosterData.subTypes.ifEmpty { listOf("sub", "dub") }

        val entries = subTypes.flatMap { lang ->
            val dto = runCatching {
                client.newCall(
                    GET(
                        "$apiUrl/anime/${hosterData.slug}/episodes/${hosterData.epNum}/sources?provider=${hosterData.serverId}&lang=$lang&server=${hosterData.serverId}",
                        headers,
                    ),
                ).execute().use { it.parseAs<SourcesResponseDto>() }
            }.getOrNull() ?: return@flatMap emptyList()

            dto.toStreamEntries(lang, proxyBase)
        }

        return entries
            .flatMap { entry -> runCatching { resolveEntry(providerLabel, entry) }.getOrDefault(emptyList()) }
            .distinctBy { it.videoUrl }
    }

    private suspend fun resolveEntry(providerLabel: String, entry: StreamEntry): List<Video> {
        val prefix = listOf(providerLabel, entry.lang, entry.label)
            .filter { it.isNotBlank() }
            .joinToString(" - ")
        val tracks = entry.subtitles.map { Track(it.url, it.label) }
        val referer = entry.referer.ifBlank { "$baseUrl/" }

        if (entry.url.isNotBlank()) {
            val streamHeaders = refererHeaders(referer)

            // `megg` hands out a progressive MP4 instead of a playlist.
            if (!entry.isM3U8) {
                return listOf(
                    Video(
                        videoUrl = entry.url,
                        videoTitle = prefix,
                        headers = streamHeaders,
                        subtitleTracks = tracks,
                    ).withThumbnails(entry.thumbnailTrackUrl, referer),
                )
            }

            // HLS stream (direct from proxy or origin)
            val videos = runCatching {
                playlistUtils.extractFromHls(
                    playlistUrl = entry.url,
                    referer = referer,
                    masterHeaders = streamHeaders,
                    videoHeaders = streamHeaders,
                    subtitleList = tracks,
                    videoNameGen = { quality -> "$prefix - $quality" },
                )
            }.getOrDefault(emptyList())

            if (videos.isNotEmpty()) {
                val resolved = if (entry.url.needsLocalProxy()) videos.viaLocalProxy(referer) else videos
                return resolved.map { it.withThumbnails(entry.thumbnailTrackUrl, referer) }
            }
        }

        // Safety net for embed pages
        return when {
            entry.embedUrl.isEmpty() -> emptyList()

            "megaplay.buzz" in entry.embedUrl || "vidtube.site" in entry.embedUrl ->
                megaPlayVideos(prefix, entry.embedUrl)

            "flixcloud" in entry.embedUrl || "rabbit" in entry.embedUrl || "megacloud" in entry.embedUrl ->
                runCatching { universalExtractor.videosFromUrl(entry.embedUrl, headers, prefix = "$prefix - ") }.getOrDefault(emptyList())

            else -> vibePlayerVideos(prefix, entry.embedUrl)
        }
    }

    /**
     * Re-serves already-resolved media playlists through the bundled local HLS proxy.
     *
     * Two hosts cannot be handed to the player directly. `vivibebe.site` keeps its segments
     * on an image CDN that only answers when the Referer is re-issued on every segment
     * request, and `echovideo.to` returns each playlist as `image/jpeg` from an
     * extension-less URL, so the player never recognises it as HLS in the first place. The
     * proxy re-fetches with our headers, strips any fake image header off the segments, and
     * serves both playlist and segments under the content types the player expects.
     *
     * Called with the per-quality playlists [PlaylistUtils] already resolved, so everything
     * below the proxied URL is a segment.
     */
    private fun List<Video>.viaLocalProxy(referer: String): List<Video> {
        if (isEmpty()) return this
        runCatching { if (!m3u8Server.isRunning()) m3u8Server.startServer() }
        if (!m3u8Server.isRunning()) return this

        val userAgent = headers["User-Agent"]
        return map { video ->
            val proxied = runCatching {
                m3u8Server.processM3u8Url(video.videoUrl, referer.takeIf { it.isNotBlank() }, userAgent)
            }.getOrNull() ?: return@map video

            Video(
                videoUrl = proxied,
                videoTitle = video.videoTitle,
                headers = video.headers,
                subtitleTracks = video.subtitleTracks,
                audioTracks = video.audioTracks,
            )
        }
    }

    private fun refererHeaders(referer: String): Headers = headers.newBuilder()
        .apply { if (referer.isBlank()) removeAll("Referer") else set("Referer", referer) }
        .build()

    /**
     * Resolves VibePlayer-style embeds (vivibebe.site, bibiemb.xyz, ...).
     * The player page exposes a plain master playlist in its source:
     * `const src = "https://<host>/public/stream/<id>/master.m3u8"`
     * plus an optional external subtitle passed through the `?sub=` query parameter.
     */
    private suspend fun vibePlayerVideos(label: String, embedUrl: String): List<Video> {
        val embedHost = embedUrl.toHttpUrl().let { "${it.scheme}://${it.host}" }
        val html = client.newCall(GET(embedUrl, refererHeaders("$baseUrl/"))).execute().body.string()

        val masterUrl = VIBE_SRC_REGEX.find(html)?.groupValues?.get(1)
            ?: M3U8_REGEX.find(html)?.groupValues?.get(1)
            ?: return emptyList()

        val subtitles = embedUrl.toHttpUrl().queryParameter("sub")
            ?.takeIf { it.isNotBlank() }
            ?.let { listOf(Track(it, "English")) }
            ?: emptyList()

        val streamHeaders = refererHeaders("$embedHost/")

        return playlistUtils.extractFromHls(
            playlistUrl = masterUrl,
            referer = "$embedHost/",
            masterHeaders = streamHeaders,
            videoHeaders = streamHeaders,
            subtitleList = subtitles,
            videoNameGen = { quality -> "$label - $quality" },
        )
    }

    private fun megaPlayVideos(label: String, embedUrl: String): List<Video> {
        val embedHost = embedUrl.toHttpUrl().let { "${it.scheme}://${it.host}" }
        val html = client.newCall(GET(embedUrl, refererHeaders("$baseUrl/"))).execute().body.string()

        val dataId = DATA_ID_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()

        val apiHeaders = headers.newBuilder()
            .set("Referer", embedUrl)
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
        val sourcesResponse = client.newCall(
            GET("$embedHost/stream/getSources?id=$dataId", apiHeaders),
        ).execute()
        val data = sourcesResponse.parseAs<MegaPlaySourcesDto>()

        val masterUrl = data.sources?.file ?: return emptyList()
        val subtitles = data.tracks
            .filter { it.kind == "captions" && !it.file.isNullOrBlank() }
            .map { Track(it.file!!, it.label ?: "Subtitle") }
        val thumbnailTrackUrl = data.tracks
            .firstOrNull { it.kind == "thumbnails" && !it.file.isNullOrBlank() }
            ?.file
            .orEmpty()

        val streamHeaders = refererHeaders("$embedHost/")

        val videos = runCatching {
            playlistUtils.extractFromHls(
                playlistUrl = masterUrl,
                referer = "$embedHost/",
                masterHeaders = streamHeaders,
                videoHeaders = streamHeaders,
                subtitleList = subtitles,
                videoNameGen = { quality -> "$label - $quality" },
            )
        }.getOrElse {
            listOf(
                Video(
                    videoUrl = masterUrl,
                    videoTitle = "$label - Auto",
                    headers = streamHeaders,
                    subtitleTracks = subtitles,
                ),
            )
        }
        return videos.map { it.withThumbnails(thumbnailTrackUrl, "$embedHost/") }
    }

    // ============================ Seek Previews ===========================

    @Volatile
    private var imageTileHeaders = emptyMap<String, Headers>()

    @OptIn(AnimiruOnly::class)
    override suspend fun getVideoThumbnails(video: Video): ThumbnailInfo? {
        val internal = video.internalData
        if (!internal.startsWith(THUMBNAILS_PREFIX)) return null
        val payload = internal.removePrefix(THUMBNAILS_PREFIX)
        val vttUrlStr = payload.substringBefore('\n')
        val referer = payload.substringAfter('\n', "$baseUrl/")
        val vttUrl = vttUrlStr.toHttpUrlOrNull() ?: return null
        val vttHeaders = refererHeaders(referer)
        val thumbnails = VideoThumbnails.fromVtt(network.client.get(vttUrl, vttHeaders)) ?: return null
        imageTileHeaders = thumbnails.headers?.let { tileHeaders ->
            thumbnails.imageUrls.associateWith { tileHeaders }
        }.orEmpty()
        return ThumbnailInfo(
            tileInfo = thumbnails.tiles.map { TileInfo(it.imageIndex, it.timeMs, it.x, it.y, it.width, it.height) },
            imageTileUrls = thumbnails.imageUrls,
        )
    }

    @OptIn(AnimiruOnly::class)
    override suspend fun getImageTile(url: String): Bitmap? {
        val tileHeaders = imageTileHeaders[url] ?: headers
        return network.client.get(url, tileHeaders).use { BitmapFactory.decodeStream(it.body.byteStream()) }
    }

    private fun Video.withThumbnails(vttUrl: String, referer: String): Video {
        if (vttUrl.isBlank()) return this
        return Video(
            videoUrl = videoUrl,
            videoTitle = videoTitle,
            resolution = resolution,
            bitrate = bitrate,
            headers = headers,
            preferred = preferred,
            subtitleTracks = subtitleTracks,
            audioTracks = audioTracks,
            timestamps = timestamps,
            mpvArgs = mpvArgs,
            ffmpegStreamArgs = ffmpegStreamArgs,
            ffmpegVideoArgs = ffmpegVideoArgs,
            internalData = "$THUMBNAILS_PREFIX$vttUrl\n$referer",
            initialized = initialized,
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        val type = preferences.getString(PREF_TYPE_KEY, PREF_TYPE_DEFAULT) ?: PREF_TYPE_DEFAULT
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(server, ignoreCase = true) }
                .thenByDescending { it.videoTitle.contains(type, ignoreCase = true) }
                .thenByDescending { it.videoTitle.contains(quality, ignoreCase = true) }
                .thenByDescending { it.resolution ?: 0 },
        )
    }

    private fun extractSlug(url: String): String = url.substringBefore("#")
        .substringBefore("?")
        .trimEnd('/')
        .substringAfterLast('/')

    private fun parseEpisodeUrl(url: String): Pair<String, String> {
        val slug = extractSlug(url)
        val epNum = when {
            "#ep=" in url -> url.substringAfter("#ep=").substringBefore("&").substringBefore("#")
            "?ep=" in url -> url.substringAfter("?ep=").substringBefore("&").substringBefore("#")
            else -> "1"
        }
        return slug to epNum
    }

    // ============================= Preferences ============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred server",
            summary = "%s",
            entries = SERVER_LIST,
            entryValues = SERVER_LIST,
            default = PREF_SERVER_DEFAULT,
        )
        screen.addSetPreference(
            key = PREF_EXCLUDE_SERVERS_KEY,
            title = "Exclude servers",
            summary = "Select servers to exclude from episode streams",
            entries = SERVER_LIST,
            entryValues = SERVER_LIST,
            default = emptySet(),
        )
        screen.addListPreference(
            key = PREF_TYPE_KEY,
            title = "Preferred audio type",
            summary = "%s",
            entries = listOf("Sub", "Dub"),
            entryValues = listOf("SUB", "DUB"),
            default = PREF_TYPE_DEFAULT,
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            summary = "%s",
            entries = listOf("1080p", "720p", "360p"),
            entryValues = listOf("1080p", "720p", "360p"),
            default = PREF_QUALITY_DEFAULT,
        )
        screen.addSwitchPreference(
            key = PREF_ADULT_KEY,
            title = "Show adult content",
            summary = "Include 18+ titles in browse and search results.",
            default = false,
        )
    }

    companion object {
        private val DATA_ID_REGEX by lazy { Regex("""data-id=["']?(\d+)""") }

        // VibePlayer-style pages embed the master playlist in plain source.
        private val VIBE_SRC_REGEX by lazy { Regex("""const\s+src\s*=\s*"([^"]+\.m3u8[^"]*)"""") }
        private val M3U8_REGEX by lazy { Regex("""(https?://[^"'\s<>]+\.m3u8[^"'\s<>]*)""") }

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Koto"

        private const val PREF_EXCLUDE_SERVERS_KEY = "exclude_servers"

        private val SERVER_LIST = listOf("Koto", "Ken", "Wave", "Kite", "Nero", "Megg", "Pam", "Zen")

        private const val PREF_TYPE_KEY = "preferred_type"
        private const val PREF_TYPE_DEFAULT = "SUB"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"

        private const val PREF_ADULT_KEY = "show_adult"

        private const val DEFAULT_PROXY_URL = "https://og.bakayaro.live"
        private val PROXY_URL_REGEX by lazy { Regex(""""PUBLIC_PROXY_URL"\s*:\s*"([^"]+)"""") }
        private const val THUMBNAILS_PREFIX = "vtt:"
    }
}

// ==============================================================================
// Stream Proxy URL Resolution & Local Proxy Checks
// ==============================================================================

const val DEFAULT_PROXY_URL = "https://og.bakayaro.live"

fun resolveProxyUrl(tokenOrUrl: String?, isM3U8: Boolean = false, proxyBase: String = DEFAULT_PROXY_URL): String {
    if (tokenOrUrl.isNullOrBlank()) return ""
    val trimmed = tokenOrUrl.trim()
    if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed
    val base = proxyBase.trimEnd('/')
    val defaultPath = if (isM3U8) "m3u8" else "stream"
    return when {
        trimmed.startsWith("/stream/") || trimmed.startsWith("/m3u8/") || trimmed.startsWith("/hls/") -> "$base$trimmed"
        trimmed.startsWith("stream/") || trimmed.startsWith("m3u8/") || trimmed.startsWith("hls/") -> "$base/$trimmed"
        else -> "$base/$defaultPath/$trimmed"
    }
}

fun String.hostOrEmpty(): String = toHttpUrlOrNull()?.host.orEmpty()

private val PROXY_HOSTS = setOf("vivibebe.site", "echovideo.to", "krussdomi.com")

fun String.needsLocalProxy(): Boolean {
    val host = hostOrEmpty()
    return PROXY_HOSTS.any { host == it || host.endsWith(".$it") }
}

@Serializable
data class HosterData(
    val slug: String = "",
    val epNum: String = "",
    val serverId: String = "",
    val subTypes: List<String> = emptyList(),
)

@Serializable
data class StreamEntry(
    val lang: String = "",
    val url: String = "",
    val referer: String = "",
    val isM3U8: Boolean = true,
    val label: String = "",
    val embedUrl: String = "",
    val subtitles: List<SubtitleEntry> = emptyList(),
    val thumbnailTrackUrl: String = "",
)

@Serializable
data class SubtitleEntry(
    val url: String = "",
    val label: String = "",
)

// ==============================================================================
// Null-Safe DTO Data Classes (v16 Compliant)
// ==============================================================================

@Serializable
data class BrowseResponseDto(
    val data: List<AnimeItemDto> = emptyList(),
    val hasNext: Boolean = false,
)

@Serializable
data class DetailsResponseDto(
    val anime: AnimeItemDto? = null,
)

@Serializable
data class TitleDto(
    val romaji: String? = null,
    val english: String? = null,
    val native: String? = null,
    val userPreferred: String? = null,
) {
    fun best(): String = english ?: romaji ?: userPreferred ?: native ?: ""
}

@Serializable
data class CoverDto(
    val extraLarge: String? = null,
    val large: String? = null,
    val medium: String? = null,
) {
    fun best(): String? = extraLarge ?: large ?: medium
}

@Serializable
data class StudioDto(val name: String? = null)

@Serializable
data class AnimeItemDto(
    val slug: String? = null,
    val title: TitleDto? = null,
    val coverImage: CoverDto? = null,
    val bannerImage: String? = null,
    val description: String? = null,
    val genres: List<String>? = null,
    val studios: List<StudioDto>? = null,
    val status: String? = null,
    val format: String? = null,
    val year: Int? = null,
    val season: String? = null,
    val totalEpisodes: Int? = null,
    val relations: List<RelationDto>? = null,
) {
    fun toSAnime(): SAnime = SAnime.create().apply {
        title = this@AnimeItemDto.title?.best().orEmpty()
        url = slug.orEmpty()
        thumbnail_url = coverImage?.best() ?: bannerImage
        description = buildDescription()
        genre = genres?.joinToString()
        author = studios?.mapNotNull { it.name }?.joinToString()?.takeIf { it.isNotBlank() }
        status = when (this@AnimeItemDto.status?.uppercase()) {
            "RELEASING" -> SAnime.ONGOING
            "FINISHED" -> SAnime.COMPLETED
            "NOT_YET_RELEASED" -> SAnime.LICENSED
            "HIATUS" -> SAnime.ON_HIATUS
            "CANCELLED" -> SAnime.CANCELLED
            else -> SAnime.UNKNOWN
        }
        fetch_type = FetchType.Episodes
    }

    private fun buildDescription(): String {
        val plot = description?.replace(Regex("<br\\s*/?>"), "\n")?.replace(Regex("<[^>]+>"), "")?.trim()
        val meta = buildList {
            format?.let { add("Format: $it") }
            year?.let { add("Year: $it") }
            season?.let { add("Season: ${it.lowercase().replaceFirstChar { c -> c.uppercase() }}") }
            totalEpisodes?.let { add("Episodes: $it") }
        }.joinToString(" • ")
        return listOf(plot, meta).filter { !it.isNullOrBlank() }.joinToString("\n\n")
    }
}

@Serializable
data class RelationDto(
    val slug: String? = null,
    val title: TitleDto? = null,
    val coverImage: String? = null,
    val bannerImage: String? = null,
    val relationType: String? = null,
)

@Serializable
data class EpisodeDto(
    val number: Float? = null,
    val title: String? = null,
    val seasonNumber: Int? = null,
    val image: String? = null,
    val description: String? = null,
    val airDate: String? = null,
    val isFiller: Boolean? = null,
) {
    fun toSEpisode(slug: String): SEpisode = SEpisode.create().apply {
        val num = number ?: 1f
        val epLabel = if (num == num.toInt().toFloat()) num.toInt().toString() else num.toString()
        val fillerTag = if (isFiller == true) " (Filler)" else ""
        name = "Episode $epLabel${title?.takeIf { it.isNotBlank() }?.let { " - $it" } ?: ""}$fillerTag"
        episode_number = num
        url = "$slug#ep=$epLabel"
        preview_url = image
        summary = description
        date_upload = parseDate(airDate)
        fillermark = isFiller == true
    }

    private fun parseDate(date: String?): Long {
        date ?: return 0L
        return runCatching {
            java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ENGLISH).parse(date)?.time ?: 0L
        }.getOrDefault(0L)
    }
}

@Serializable
data class ServersResponseDto(
    val servers: List<ServerDto> = emptyList(),
)

@Serializable
data class ServerDto(
    val id: String? = null,
    val subTypes: List<String> = emptyList(),
)

@Serializable
data class SourcesResponseDto(
    val sources: List<SourceItemDto> = emptyList(),
    val subtitles: List<ApiSubtitleDto> = emptyList(),
    val embeds: List<EmbedDto> = emptyList(),
    val embedOptions: List<EmbedOptionDto> = emptyList(),
) {
    /**
     * Labels the site shows for each embed. `embedOptions` wins over `embeds` because it
     * carries the player names users actually see (E-Koto, E-Wish, E-Neko, E-Ken).
     */
    private fun labelsByUrl(): Map<String, String> = buildMap {
        embeds.forEach { embed ->
            val url = embed.url ?: return@forEach
            embed.server?.takeIf { it.isNotBlank() }?.let { put(url, it) }
        }
        embedOptions.forEach { option ->
            val url = option.url ?: return@forEach
            option.label?.takeIf { it.isNotBlank() }?.let { put(url, it) }
        }
    }

    private fun captionTracks(): List<ApiSubtitleDto> = subtitles.filter {
        val kind = it.kind?.lowercase()
        kind == null || kind == "captions" || kind == "subtitles"
    }

    fun toStreamEntries(lang: String, proxyBase: String): List<StreamEntry> {
        val labels = labelsByUrl()
        val thumbnailTrackUrl = subtitles
            .firstOrNull { it.kind.equals("thumbnails", ignoreCase = true) }
            ?.let { sub ->
                val raw = sub.file ?: sub.url ?: return@let ""
                resolveProxyUrl(raw, isM3U8 = false, proxyBase = proxyBase)
            }
            .orEmpty()
        val tracks = captionTracks().mapNotNull { sub ->
            val raw = sub.file ?: sub.url ?: return@mapNotNull null
            val resolved = resolveProxyUrl(raw, isM3U8 = false, proxyBase = proxyBase)
            if (resolved.isEmpty()) return@mapNotNull null
            val finalUrl = if (resolved.contains(".vtt") || resolved.contains("?")) {
                resolved
            } else {
                "$resolved?ext=.vtt"
            }
            SubtitleEntry(url = finalUrl, label = sub.label ?: "English")
        }

        return sources.mapNotNull { src ->
            val streamUrl = resolveProxyUrl(src.url, isM3U8 = src.isM3U8 ?: true, proxyBase = proxyBase)
            val embedUrl = src.embedUrl?.takeIf { it.startsWith("http") }.orEmpty()
            if (streamUrl.isEmpty() && embedUrl.isEmpty()) return@mapNotNull null

            StreamEntry(
                lang = lang.uppercase(),
                url = streamUrl,
                referer = "https://anikage.cc/",
                isM3U8 = src.isM3U8 ?: true,
                label = src.embedUrl?.let { labels[it] } ?: src.server ?: src.quality.orEmpty(),
                embedUrl = embedUrl,
                subtitles = tracks,
                thumbnailTrackUrl = thumbnailTrackUrl,
            )
        }
    }
}

@Serializable
data class ApiSubtitleDto(
    val file: String? = null,
    val url: String? = null,
    val label: String? = null,
    val kind: String? = null,
)

@Serializable
data class EmbedDto(
    val url: String? = null,
    val server: String? = null,
)

@Serializable
data class EmbedOptionDto(
    val url: String? = null,
    val label: String? = null,
)

@Serializable
data class SourceItemDto(
    val embedUrl: String? = null,
    val url: String? = null,
    val quality: String? = null,
    val isM3U8: Boolean? = null,
    val server: String? = null,
)

@Serializable
data class MegaPlaySourcesDto(
    val sources: MegaPlayFileDto? = null,
    val tracks: List<MegaPlayTrackDto> = emptyList(),
)

@Serializable
data class MegaPlayFileDto(
    val file: String? = null,
)

@Serializable
data class MegaPlayTrackDto(
    val file: String? = null,
    val label: String? = null,
    val kind: String? = null,
)
