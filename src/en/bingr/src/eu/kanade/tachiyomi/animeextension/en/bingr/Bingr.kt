package eu.kanade.tachiyomi.animeextension.en.bingr

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.AnimeSource
import eu.kanade.tachiyomi.animesource.AnimeSourceFactory
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.MirrorPreferences
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.extractNextJs
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class BingrFactory : AnimeSourceFactory {
    override fun createSources(): List<AnimeSource> = listOf(
        BingrAnime(),
        BingrMedia(),
    )
}

abstract class BingrBase(
    override val name: String,
    private val serversList: List<String>,
    private val defaultServer: String,
) : AniSource(),
    ConfigurableAnimeSource {

    override val lang = "en"
    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val mirrorPrefs by lazy { MirrorPreferences(preferences, MIRRORS, "Mirror") }

    override val baseUrl: String
        get() = mirrorPrefs.baseUrl

    /** The site's API lives on the `api.` subdomain of whichever domain it is served from. */
    protected val apiUrl get() = "https://api.${baseUrl.toHttpUrl().host}/api"

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(4)

    private val siteHeaders get() = headers.newBuilder()
        .set("Referer", "$baseUrl/")
        .build()

    protected val apiHeaders get() = siteHeaders.newBuilder()
        .set("Origin", baseUrl)
        .build()

    private val playlistUtils get() = PlaylistUtils(client, apiHeaders)

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ) = SAnimeUpdate(
        anime = if (fetchDetails) fetchDetails(anime) else anime,
        episodes = if (fetchEpisodes) fetchEpisodes(anime) else episodes,
    )

    protected abstract suspend fun fetchDetails(anime: SAnime): SAnime

    protected abstract suspend fun fetchEpisodes(anime: SAnime): List<SEpisode>

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val episodeUrl = getEpisodeUrl(episode)
        val player = fetchWatchPage(episodeUrl).use { it.extractNextJs<PlayerDto>() }
            ?: throw Exception("Could not find the player on the episode page")
        val sources = Sealed.open(player.sealed).parseAs<SourcesDto>()
        val servers = sources.servers.ifEmpty { listOfNotNull(sources.provider) }

        return servers.groupBy { it.label.replace(SERVER_VARIANT_REGEX, "").trim() }
            .map { (hosterName, group) ->
                val serverSources = group.map { server ->
                    val sourcesUrl = "$baseUrl/api/sources".toHttpUrl().newBuilder().apply {
                        player.media.toSourcesQuery(player.token, server.id).forEach { (name, value) -> addQueryParameter(name, value) }
                    }.build()
                    ServerSourceData(
                        label = server.label,
                        sourcesUrl = sourcesUrl.toString(),
                        sealed = player.sealed.takeIf { server.id == sources.provider?.id },
                    )
                }
                Hoster(
                    hosterUrl = episodeUrl,
                    hosterName = hosterName,
                    internalData = HosterData(serverSources).toJsonString(),
                )
            }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<HosterData>()
        return withContext(Dispatchers.IO) {
            val results = data.sources.map { source ->
                val videoLabel = source.label.removePrefix(hoster.hosterName).trim().ifEmpty { source.label }
                async {
                    runCatching {
                        val sealed = source.sealed ?: fetchSources(source.sourcesUrl)
                        val sources = Sealed.open(sealed).parseAs<SourcesDto>()
                        sources.streams.flatMap { streamVideos(it, videoLabel) }
                    }
                }
            }.awaitAll()
            val videos = results.flatMap { it.getOrDefault(emptyList()) }
            if (videos.isNotEmpty()) return@withContext videos
            results.firstNotNullOfOrNull { it.exceptionOrNull() }?.let { throw it }
            emptyList()
        }
    }

    /** Requests another server's streams, retrying while the site answers with a server error, as its player does. */
    private suspend fun fetchSources(url: String): String {
        var response = client.get(url, siteHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false)
        for (wait in SOURCES_RETRY_DELAYS) {
            if (response.code < 500) break
            response.close()
            delay(wait)
            response = client.get(url, siteHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false)
        }
        response.use {
            if (!it.isSuccessful) throw IOException("HTTP error ${it.code}, reload the episode and retry")
            return it.body.string().trim()
        }
    }

    private fun streamVideos(stream: StreamDto, server: String): List<Video> {
        val subtitles = stream.subtitleTracks()
        val videoHeaders = if (stream.noReferrer) headers else apiHeaders
        if (stream.type == "hls" || ".m3u8" in stream.url) {
            val videos = runCatching {
                playlistUtils.extractFromHls(
                    playlistUrl = stream.url,
                    referer = if (stream.noReferrer) null else "$baseUrl/",
                    masterHeaders = videoHeaders,
                    videoHeaders = videoHeaders,
                    videoNameGen = { "$server - $it" },
                    subtitleList = subtitles,
                )
            }.getOrDefault(emptyList())
            if (videos.isNotEmpty()) return videos
        }
        val titleSuffix = stream.label?.takeIf { !it.equals(server, ignoreCase = true) }
            ?: stream.quality
            ?: "Auto"
        return listOf(
            Video(
                videoUrl = stream.url,
                videoTitle = "$server - $titleSuffix",
                headers = videoHeaders,
                subtitleTracks = subtitles,
            ),
        )
    }

    /**
     * Fetches an episode's watch page. Watch pages are behind a Cloudflare check, which the app's
     * client passes with the cookies the WebView keeps once the check is completed there.
     */
    private suspend fun fetchWatchPage(url: String): Response {
        val response = client.get(url, siteHeaders, CacheControl.FORCE_NETWORK, ensureSuccess = false)
        if (response.isSuccessful) return response
        response.close()
        if (response.code == 403) throw IOException(CHECK_MESSAGE)
        throw IOException("HTTP error ${response.code}")
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val server = preferences.getString(PREF_SERVER_KEY, defaultServer)!!
        return sortedByDescending { it.hosterName.equals(server, ignoreCase = true) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!
        return sortedWith(
            compareBy<Video> { it.audioOrder() }
                .thenByDescending { quality in it.videoTitle }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    private fun Video.audioOrder(): Int = when {
        HSUB_REGEX.containsMatchIn(videoTitle) -> 1
        SUB_REGEX.containsMatchIn(videoTitle) -> 0
        DUB_REGEX.containsMatchIn(videoTitle) -> 2
        else -> 3
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        mirrorPrefs.setupPreferenceScreen(screen)
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = defaultServer,
            title = "Preferred server",
            summary = "%s",
            entries = serversList,
            entryValues = serversList,
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred quality",
            summary = "%s",
            entries = QUALITIES,
            entryValues = QUALITIES,
        )
    }

    companion object {
        private val MIRRORS = arrayOf(
            "bingr.ac" to "https://bingr.ac",
            "bingr.st" to "https://bingr.st",
        )

        private val SOURCES_RETRY_DELAYS = listOf(800.milliseconds, 2.seconds, 4.seconds)

        private const val CHECK_MESSAGE = "Open the title in WebView, start playback, reload that page and complete Bingr's check, then retry"

        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")
        private val SERVER_VARIANT_REGEX = Regex("""\s+(?:Sub|Dub|Multi)$""", RegexOption.IGNORE_CASE)
        private val SUB_REGEX = Regex("""\bSub\b""", RegexOption.IGNORE_CASE)
        private val HSUB_REGEX = Regex("""\b(?:HSub|Hard\s*Sub)\b""", RegexOption.IGNORE_CASE)
        private val DUB_REGEX = Regex("""\bDub\b""", RegexOption.IGNORE_CASE)

        private const val PREF_SERVER_KEY = "preferred_server_label"
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private val QUALITIES = listOf("1080p", "720p", "480p", "360p")
        private const val PREF_QUALITY_DEFAULT = "1080p"
    }
}

class BingrAnime :
    BingrBase(
        name = "Bingr (Anime)",
        serversList = SERVERS,
        defaultServer = DEFAULT_SERVER,
    ) {

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchAnimesPage("$apiUrl/anime/trending?page=$page")

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchAnimesPage("$apiUrl/anime/discover?page=$page&sort=START_DATE_DESC")

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val url = if (query.isNotBlank()) {
            "$apiUrl/anime/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("page", page.toString())
                .build()
        } else {
            "$apiUrl/anime/discover".toHttpUrl().newBuilder().apply {
                addQueryParameter("page", page.toString())
                filters.filterIsInstance<Filters.UriPartFilter>().forEach { filter ->
                    val value = filter.toUriPart()
                    if (value.isNotEmpty()) addQueryParameter(filter.parameter, value)
                }
            }.build()
        }
        return fetchAnimesPage(url.toString())
    }

    private suspend fun fetchAnimesPage(url: String): AnimesPage = client.get(url, apiHeaders).parseAs<AnimePageDto>().toAnimesPage()

    override fun getFilterList() = AnimeFilterList(
        Filters.SortFilter(),
        Filters.FormatFilter(),
        Filters.StatusFilter(),
        Filters.SeasonFilter(),
        Filters.GenreFilter(),
    )

    override suspend fun fetchDetails(anime: SAnime): SAnime = client.get("$apiUrl/anime/${anime.url}", apiHeaders).parseAs<AnimeDto>().toSAnime()

    override suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> {
        val episodes = mutableListOf<SEpisode>()
        var season: Int? = null
        for (chunk in 1..MAX_EPISODE_CHUNKS) {
            val dto = client.get("$apiUrl/anime/${anime.url}/episodes?chunk=$chunk", apiHeaders).parseAs<EpisodesDto>()
            val chunkSeason = season ?: dto.season ?: 1
            season = chunkSeason
            dto.episodes.mapTo(episodes) { it.toSEpisode(anime.url, chunkSeason) }
            if (!dto.hasNextPage || dto.episodes.isEmpty()) break
        }
        return episodes.sortedByDescending { it.episode_number }
    }

    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl/anime/${anime.url}"

    override fun getEpisodeUrl(episode: SEpisode): String = "$baseUrl/watch/anime/${episode.url}"

    companion object {
        private const val MAX_EPISODE_CHUNKS = 100
        private val SERVERS = listOf("Edge", "Katana", "Ronin", "Shogun", "Ninja")
        private const val DEFAULT_SERVER = "Edge"
    }
}

class BingrMedia :
    BingrBase(
        name = "Bingr (Movies & TV)",
        serversList = SERVERS,
        defaultServer = DEFAULT_SERVER,
    ) {

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchMediaPage("$apiUrl/trending/all?page=$page")

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchCombinedDiscover(page, AnimeFilterList())

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val typeFilter = filters.filterIsInstance<Filters.MediaTypeFilter>().firstOrNull()?.toUriPart() ?: "multi"
        if (query.isNotBlank()) {
            val url = "$apiUrl/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .addQueryParameter("type", typeFilter)
                .addQueryParameter("page", page.toString())
                .build()
            return fetchMediaPage(url.toString())
        }

        val otherFilters = filters.filterIsInstance<Filters.UriPartFilter>().filter { it !is Filters.MediaTypeFilter }
        val hasCustomFilters = otherFilters.any { filter ->
            val value = filter.toUriPart()
            value.isNotEmpty() && !(filter is Filters.MediaSortFilter && value == "popularity.desc")
        }

        return when (typeFilter) {
            "movie", "tv" -> fetchDiscover(typeFilter, page, otherFilters)

            else -> if (hasCustomFilters) {
                fetchCombinedDiscover(page, filters)
            } else {
                fetchMediaPage("$apiUrl/trending/all?page=$page")
            }
        }
    }

    private suspend fun fetchDiscover(type: String, page: Int, filters: List<Filters.UriPartFilter>): AnimesPage {
        val url = "$apiUrl/discover/$type".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            filters.forEach { filter ->
                val value = filter.toUriPart()
                if (value.isNotEmpty()) addQueryParameter(filter.parameter, value)
            }
        }.build()
        return fetchMediaPage(url.toString())
    }

    private suspend fun fetchCombinedDiscover(page: Int, filters: AnimeFilterList): AnimesPage = coroutineScope {
        val otherFilters = filters.filterIsInstance<Filters.UriPartFilter>().filter { it !is Filters.MediaTypeFilter }
        val moviesDeferred = async { fetchDiscover("movie", page, otherFilters) }
        val tvDeferred = async { fetchDiscover("tv", page, otherFilters) }
        val movies = moviesDeferred.await()
        val tv = tvDeferred.await()

        val merged = buildList {
            val maxSize = maxOf(movies.animes.size, tv.animes.size)
            for (i in 0 until maxSize) {
                if (i < movies.animes.size) add(movies.animes[i])
                if (i < tv.animes.size) add(tv.animes[i])
            }
        }
        AnimesPage(merged, movies.hasNextPage || tv.hasNextPage)
    }

    private suspend fun fetchMediaPage(url: String): AnimesPage = client.get(url, apiHeaders).parseAs<AnimePageDto>().toAnimesPage(isMediaSource = true)

    override fun getFilterList() = AnimeFilterList(
        Filters.MediaTypeFilter(),
        Filters.MediaSortFilter(),
        Filters.MediaGenreFilter(),
    )

    override suspend fun fetchDetails(anime: SAnime): SAnime = client.get("$apiUrl/details/${anime.url}", apiHeaders).parseAs<AnimeDto>().toSAnime(isMediaSource = true)

    override suspend fun fetchEpisodes(anime: SAnime): List<SEpisode> {
        val parts = anime.url.split("/", limit = 2)
        val type = parts.getOrNull(0) ?: "movie"
        val id = parts.getOrNull(1) ?: anime.url

        if (type == "movie") {
            return listOf(
                SEpisode.create().apply {
                    url = "movie/$id"
                    name = "Movie"
                    episode_number = 1f
                },
            )
        }

        val details = client.get("$apiUrl/details/tv/$id", apiHeaders).parseAs<AnimeDto>()
        val seasons = details.seasons.orEmpty()
            .filter { it.season > 0 }
            .ifEmpty { details.seasons.orEmpty() }
            .sortedBy { it.season }

        val semaphore = Semaphore(4)
        val seasonEpisodes = coroutineScope {
            seasons.map { season ->
                async {
                    semaphore.withPermit {
                        val dto = client.get("$apiUrl/episodes/$id/${season.season}", apiHeaders).parseAs<EpisodesDto>()
                        season.season to dto.episodes
                    }
                }
            }.awaitAll()
        }

        var counter = 1f
        return seasonEpisodes.flatMap { (seasonNum, eps) ->
            eps.map { ep ->
                ep.toMediaSEpisode(id, seasonNum, counter++)
            }
        }.reversed()
    }

    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl/${anime.url}"

    override fun getEpisodeUrl(episode: SEpisode): String = "$baseUrl/watch/${episode.url}"

    companion object {
        private val SERVERS = listOf("Edge", "Prism", "Zephyr", "Comet", "Nimbus", "Flux", "Citadel", "Ember")
        private const val DEFAULT_SERVER = "Edge"
    }
}
