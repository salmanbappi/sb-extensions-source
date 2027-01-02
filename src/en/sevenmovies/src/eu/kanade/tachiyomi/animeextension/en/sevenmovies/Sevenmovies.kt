package eu.kanade.tachiyomi.animeextension.en.sevenmovies

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.HttpException
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.CacheControl
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class Sevenmovies :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(4)

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Referer", "$baseUrl/")

    private val playerHeaders: Headers
        get() = super.headersBuilder()
            .set("Referer", "$PLAYER_BASE_URL/")
            .set("Origin", PLAYER_BASE_URL)
            .build()

    private val playlistUtils by lazy { PlaylistUtils(client, playerHeaders) }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val url = "$baseUrl/api/discover".toHttpUrl().newBuilder()
            .addQueryParameter("type", "movie")
            .addQueryParameter("sort", "popular")
            .addQueryParameter("page", page.toString())
            .build()
        return fetchDiscoverPage(url.toString())
    }

    // ============================== Latest ================================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val url = "$baseUrl/api/discover".toHttpUrl().newBuilder()
            .addQueryParameter("type", "movie")
            .addQueryParameter("sort", "newest")
            .addQueryParameter("page", page.toString())
            .build()
        return fetchDiscoverPage(url.toString())
    }

    // ============================== Search ================================
    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val trimmedQuery = query.trim().take(MAX_SEARCH_QUERY_LENGTH).trim()
        if (trimmedQuery.isNotEmpty()) {
            val url = "$baseUrl/api/search".toHttpUrl().newBuilder()
                .addQueryParameter("v", "5")
                .addQueryParameter("q", trimmedQuery)
                .build()
            val dto = client.get(url.toString(), headers, ensureSuccess = false).use { response ->
                if (response.code == 400) return AnimesPage(emptyList(), hasNextPage = false)
                if (!response.isSuccessful) throw HttpException(response.code)
                response.parseAs<SearchResponseDto>()
            }
            val items = dto.results
                .filter { it.id > 0 && it.title.isNotBlank() && (it.mediaType == "movie" || it.mediaType == "tv") }
                .map { it.toSAnime() }
            return AnimesPage(items, hasNextPage = false)
        }

        val url = "$baseUrl/api/discover".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
            filters.filterIsInstance<Filters.UriPartFilter>().forEach { filter ->
                val value = filter.toUriPart()
                if (value.isNotEmpty()) {
                    addQueryParameter(filter.param, value)
                }
            }
        }.build()
        return fetchDiscoverPage(url.toString())
    }

    private suspend fun fetchDiscoverPage(url: String): AnimesPage {
        val dto = client.get(url, headers).parseAs<DiscoverResponseDto>()
        val items = dto.items.filter { it.id > 0 && it.title.isNotBlank() }.map { it.toSAnime() }
        return AnimesPage(items, hasNextPage = dto.page < dto.totalPages)
    }

    override fun getFilterList(): AnimeFilterList = Filters.getFilterList()

    // ===================== Anime Details & Episodes =======================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val parts = anime.url.trim('/').split('/')
        val isTv = parts.firstOrNull() == "tv"
        val tmdbId = parts.getOrNull(1) ?: throw IOException("Invalid media ID: ${anime.url}")

        return if (isTv) {
            val tvDto = if (fetchDetails || fetchEpisodes) {
                client.get("$baseUrl/api/tmdb?path=/tv/$tmdbId", headers).parseAs<TmdbTvDto>()
            } else {
                null
            }
            val updatedAnime = if (fetchDetails && tvDto != null) {
                SAnime.create().apply {
                    url = anime.url
                    title = tvDto.name?.takeIf { it.isNotBlank() } ?: anime.title
                    thumbnail_url = tvDto.posterPath?.let { "$TMDB_IMAGE_BASE$it" } ?: anime.thumbnail_url
                    description = tvDto.overview?.takeIf { it.isNotBlank() } ?: anime.description
                    genre = tvDto.genres.joinToString(", ") { it.name }.takeIf { it.isNotBlank() }
                    status = parseStatus(tvDto.status)
                }
            } else {
                anime
            }
            val updatedEpisodes = if (fetchEpisodes && tvDto != null) {
                fetchTvEpisodes(tmdbId, tvDto.seasons)
            } else {
                episodes
            }
            SAnimeUpdate(updatedAnime, updatedEpisodes)
        } else {
            val updatedAnime = if (fetchDetails) {
                val movieDto = client.get("$baseUrl/api/tmdb?path=/movie/$tmdbId", headers).parseAs<TmdbMovieDto>()
                SAnime.create().apply {
                    url = anime.url
                    title = movieDto.title?.takeIf { it.isNotBlank() } ?: anime.title
                    thumbnail_url = movieDto.posterPath?.let { "$TMDB_IMAGE_BASE$it" } ?: anime.thumbnail_url
                    description = movieDto.overview?.takeIf { it.isNotBlank() } ?: anime.description
                    genre = movieDto.genres.joinToString(", ") { it.name }.takeIf { it.isNotBlank() }
                    status = SAnime.COMPLETED
                }
            } else {
                anime
            }
            val updatedEpisodes = if (fetchEpisodes) {
                listOf(
                    SEpisode.create().apply {
                        url = "movie/$tmdbId"
                        name = "Movie"
                        episode_number = 1f
                    },
                )
            } else {
                episodes
            }
            SAnimeUpdate(updatedAnime, updatedEpisodes)
        }
    }

    private suspend fun fetchTvEpisodes(tmdbId: String, seasons: List<TmdbSeasonSummaryDto>): List<SEpisode> = coroutineScope {
        val regularSeasons = seasons.filter { it.seasonNumber > 0 && it.episodeCount > 0 }
        val semaphore = Semaphore(4)
        regularSeasons.map { season ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    runCatching {
                        val dto = client.get("$baseUrl/api/tv/$tmdbId/season/${season.seasonNumber}", headers)
                            .parseAs<TmdbSeasonDto>()
                        dto.episodes.map { ep ->
                            val epNum = ep.episodeNumber
                            val sNum = if (ep.seasonNumber > 0) ep.seasonNumber else season.seasonNumber
                            SEpisode.create().apply {
                                url = "tv/$tmdbId/$sNum/$epNum"
                                name = buildString {
                                    append("S${sNum}E$epNum")
                                    ep.name?.takeIf { it.isNotBlank() }?.let { append(" - $it") }
                                }
                                episode_number = epNum.toFloat()
                                date_upload = parseAirDate(ep.airDate)
                                scanlator = "Season $sNum"
                            }
                        }
                    }.getOrDefault(emptyList())
                }
            }
        }.awaitAll().flatten().sortedWith(
            compareByDescending<SEpisode> { it.url.split('/').getOrNull(2)?.toIntOrNull() ?: 0 }
                .thenByDescending { it.episode_number },
        )
    }

    private fun parseStatus(raw: String?): Int = when (raw?.lowercase(Locale.ROOT)) {
        "returning series", "in production" -> SAnime.ONGOING
        "ended", "canceled" -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    private fun parseAirDate(raw: String?): Long {
        if (raw.isNullOrBlank()) return 0L
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(raw)?.time ?: 0L
        }.getOrDefault(0L)
    }

    override fun getAnimeUrl(anime: SAnime): String = "$baseUrl/${anime.url.trimStart('/')}"

    override fun getEpisodeUrl(episode: SEpisode): String {
        val parts = episode.url.trim('/').split('/')
        return if (parts.firstOrNull() == "tv" && parts.size >= 4) {
            "$baseUrl/tv/${parts[1]}/watch?s=${parts[2]}&e=${parts[3]}"
        } else {
            val id = parts.getOrNull(1).orEmpty()
            "$baseUrl/movie/$id/watch"
        }
    }

    // ========================= Hosters & Videos ===========================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val parts = episode.url.trim('/').split('/')
        val isTv = parts.firstOrNull() == "tv"
        val tmdbId = parts.getOrNull(1) ?: throw IOException("Invalid episode URL: ${episode.url}")
        val season = parts.getOrNull(2)
        val epNum = parts.getOrNull(3)

        val embedUrl = if (isTv && season != null && epNum != null) {
            "$PLAYER_BASE_URL/tv/$tmdbId/$season/$epNum"
        } else {
            "$PLAYER_BASE_URL/movie/$tmdbId"
        }

        val embedHtml = client.get(embedUrl, headers, CacheControl.FORCE_NETWORK).use { it.body.string() }
        val unescaped = embedHtml.replace("\\\"", "\"")
        val token = TOKEN_REGEX.find(unescaped)?.groupValues?.get(1)
            ?: throw IOException("Could not obtain playback token")

        val kind = if (isTv) "tv" else "movie"
        val defaultSourcesUrl = buildSourcesUrl(kind, tmdbId, DEFAULT_PROVIDER_ID, token, season, epNum)
        val reqHeaders = playerHeaders.newBuilder().set("Referer", embedUrl).build()

        val initialSealed = runCatching {
            client.get(defaultSourcesUrl, reqHeaders, CacheControl.FORCE_NETWORK).use { it.body.string().trim() }
        }.getOrNull()

        val servers = initialSealed
            ?.takeIf { it.startsWith("v1.") }
            ?.let { runCatching { Sealed.open(it).parseAs<SourcesDto>().servers }.getOrNull() }
            ?.takeIf { it.isNotEmpty() }
            ?: FALLBACK_SERVERS

        return servers.map { server ->
            val srcUrl = buildSourcesUrl(kind, tmdbId, server.id, token, season, epNum)
            val data = HosterDataDto(
                label = server.label,
                sourcesUrl = srcUrl,
                refererUrl = embedUrl,
                sealed = initialSealed.takeIf { server.id == DEFAULT_PROVIDER_ID },
            )
            Hoster(
                hosterUrl = embedUrl,
                hosterName = server.label,
                internalData = data.toJsonString(),
            )
        }
    }

    private fun buildSourcesUrl(
        kind: String,
        tmdbId: String,
        provider: String,
        token: String,
        season: String?,
        episode: String?,
    ): String = "$PLAYER_BASE_URL/api/sources".toHttpUrl().newBuilder().apply {
        addQueryParameter("kind", kind)
        addQueryParameter("provider", provider)
        addQueryParameter("t", token)
        addQueryParameter("tmdb", tmdbId)
        if (kind == "tv" && season != null && episode != null) {
            addQueryParameter("s", season)
            addQueryParameter("e", episode)
        }
    }.build().toString()

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val data = hoster.internalData.parseAs<HosterDataDto>()
        val sealed = data.sealed ?: run {
            val reqHeaders = playerHeaders.newBuilder().set("Referer", data.refererUrl).build()
            client.get(data.sourcesUrl, reqHeaders, CacheControl.FORCE_NETWORK).use { it.body.string().trim() }
        }
        val dto = Sealed.open(sealed).parseAs<SourcesDto>()
        if (dto.streams.isEmpty()) {
            dto.error?.takeIf { it.isNotBlank() }?.let { throw IOException(it) }
            return emptyList()
        }

        return withContext(Dispatchers.IO) {
            dto.streams.flatMap { stream ->
                val subtitles = stream.subtitles.mapNotNull { it.toTrack() }
                val streamLabel = stream.label?.takeIf { it.isNotBlank() } ?: data.label
                if (stream.type.equals("hls", ignoreCase = true) || ".m3u8" in stream.url) {
                    val hlsVideos = runCatching {
                        playlistUtils.extractFromHls(
                            playlistUrl = stream.url,
                            referer = "$PLAYER_BASE_URL/",
                            masterHeaders = playerHeaders,
                            videoHeaders = playerHeaders,
                            videoNameGen = { "$streamLabel - $it" },
                            subtitleList = subtitles,
                        )
                    }.getOrDefault(emptyList())
                    if (hlsVideos.isNotEmpty()) return@flatMap hlsVideos
                }
                val quality = stream.quality?.takeIf { it.isNotBlank() } ?: "Auto"
                listOf(
                    Video(
                        videoUrl = stream.url,
                        videoTitle = "$streamLabel - $quality",
                        headers = playerHeaders,
                        subtitleTracks = subtitles,
                    ),
                )
            }
        }
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val preferred = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT
        return sortedByDescending { it.hosterName.equals(preferred, ignoreCase = true) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val preferredQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        return sortedWith(
            compareByDescending<Video> { preferredQuality in it.videoTitle }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    // ============================= Preferences ============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "Preferred server",
            summary = "%s",
            entries = SERVER_LABELS,
            entryValues = SERVER_LABELS,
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
        private const val PLAYER_BASE_URL = "https://vidly.pro"
        private const val TMDB_IMAGE_BASE = "https://image.tmdb.org/t/p/w500"
        private const val DEFAULT_PROVIDER_ID = "orbit"
        private const val MAX_SEARCH_QUERY_LENGTH = 100

        private val TOKEN_REGEX = Regex(""""token":"([^"]+)"""")
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")

        private val FALLBACK_SERVERS = listOf(
            ProviderRefDto("orbit", "Edge", "HD"),
            ProviderRefDto("prism", "Prism", "MULTI"),
            ProviderRefDto("zephyr", "Zephyr", "4K"),
            ProviderRefDto("comet", "Comet", "HD"),
            ProviderRefDto("nimbus", "Nimbus", "HD"),
            ProviderRefDto("flux", "Flux", "MULTI"),
            ProviderRefDto("citadel", "Citadel", "MULTI"),
            ProviderRefDto("ember", "Ember", "MULTI"),
        )

        private val SERVER_LABELS = FALLBACK_SERVERS.map { it.label }
        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Edge"

        private val QUALITIES = listOf("2160p", "1080p", "720p", "480p", "360p")
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
    }
}
