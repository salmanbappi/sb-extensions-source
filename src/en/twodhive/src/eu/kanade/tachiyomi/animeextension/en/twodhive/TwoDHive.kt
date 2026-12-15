package eu.kanade.tachiyomi.animeextension.en.twodhive

import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animeextension.en.twodhive.TwoDHiveFilters.CatalogFilter
import eu.kanade.tachiyomi.animeextension.en.twodhive.TwoDHiveFilters.GenreFilter
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.cloudflareinterceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import uy.kohesive.injekt.injectLazy
import java.net.URLEncoder

@Source
abstract class TwoDHive :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor(CloudflareInterceptor(network.client))

    private val proxy by lazy { TwoDHiveProxy(client) }
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val extractors by lazy { TwoDHiveExtractors(client, headers, json, playlistUtils, proxy) }

    private inline fun <reified T> Response.parseAs(): T = json.decodeFromString(body.string())

    // ============================== Popular ==============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(GET("$baseUrl/?list=top&page=$page#anime-list", headers)).execute().use {
            parsePopularResponse(it)
        }
    }

    private fun parsePopularResponse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val animeList = document.select("a[href^=/anime?anime=], a[href*=/anime?anime=]")
            .distinctBy { it.attr("href") }
            .mapNotNull { element ->
                val href = element.attr("href")
                val title = element.selectFirst("img")?.attr("alt")?.takeIf { it.isNotBlank() }
                    ?: element.text().trim().takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val cover = element.selectFirst("img")?.let { img ->
                    img.attr("src").ifBlank { img.attr("data-src") }
                } ?: ""

                SAnime.create().apply {
                    this.url = href
                    this.title = title
                    this.thumbnail_url = cover
                }
            }

        val hasNextPage = document.selectFirst("a:contains(Next), a[href*=&page=]") != null
        return AnimesPage(animeList, hasNextPage)
    }

    // ============================== Latest ==============================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(GET("$baseUrl/?list=latest&page=$page#anime-list", headers)).execute().use {
            parsePopularResponse(it)
        }
    }

    // ============================== Search ==============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(buildSearchRequest(page, query, filters)).execute().use { parseSearchResponse(it) }
    }

    private fun buildSearchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        if (query.isNotBlank()) {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            return GET("$baseUrl/api/search?q=$encodedQuery", headers)
        }

        var genre = ""
        var catalog = "top"
        for (filter in filters) {
            when (filter) {
                is GenreFilter -> genre = filter.selected
                is CatalogFilter -> catalog = filter.selected
                else -> {}
            }
        }

        return if (genre.isNotBlank()) {
            val encodedGenre = URLEncoder.encode(genre, "UTF-8")
            GET("$baseUrl/genre?genre=$encodedGenre", headers)
        } else if (catalog == "movies") {
            GET("$baseUrl/movies?page=$page", headers)
        } else {
            GET("$baseUrl/?list=$catalog&page=$page#anime-list", headers)
        }
    }

    private fun parseSearchResponse(response: Response): AnimesPage {
        val contentType = response.header("Content-Type") ?: ""
        if (contentType.contains("application/json") || response.request.url.encodedPath.contains("/api/search")) {
            val searchDto = runCatching { response.parseAs<SearchResponseDto>() }.getOrNull()

            val animeList = searchDto?.results?.mapNotNull { dto ->
                val malId = dto.id ?: return@mapNotNull null
                SAnime.create().apply {
                    url = "/anime?anime=$malId"
                    title = dto.englishTitle?.takeIf { it.isNotBlank() } ?: dto.title ?: "Anime $malId"
                    thumbnail_url = dto.coverImageUrl?.takeIf { it.isNotBlank() }
                        ?: dto.imageUrl
                        ?: dto.smallImageUrl
                }
            } ?: emptyList()

            return AnimesPage(animeList, false)
        }

        return parsePopularResponse(response)
    }

    // ============================== Details & Episodes ==============================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) {
            return SAnimeUpdate(anime, episodes)
        }

        val (document, currentUrl) = withContext(Dispatchers.IO) {
            client.newCall(GET("$baseUrl${anime.url}", headers)).execute().use {
                it.asJsoup() to it.request.url.toString()
            }
        }

        val updatedAnime = if (fetchDetails) animeDetailsParse(document) else anime
        val updatedEpisodes = if (fetchEpisodes) parseEpisodeList(document, currentUrl) else episodes
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun animeDetailsParse(document: Document): SAnime {
        val anime = SAnime.create()
        val title = document.selectFirst("h1")?.text()?.trim() ?: ""
        anime.title = title

        val cover = document.selectFirst("img[alt*='poster'], div[class*='aspect-'] img")
            ?.let { img -> img.attr("src").ifBlank { img.attr("data-src") } }
        if (!cover.isNullOrBlank()) {
            anime.thumbnail_url = cover
        }

        val synopsis = document.select("p.text-haze, p.leading-6").firstOrNull { it.text().isNotBlank() }?.text()?.trim()
        anime.description = synopsis

        val genres = document.select("a[href^=/genre?genre=]").map { it.text().trim() }
            .filter { it.isNotBlank() }
        anime.genre = genres.joinToString(", ")

        val chips = document.select(".detail-chip").map { it.text().trim() }
        val statusText = chips.firstOrNull { it.contains("Finished", true) || it.contains("Releasing", true) || it.contains("Currently", true) }
        anime.status = when {
            statusText?.contains("Finished", true) == true -> SAnime.COMPLETED
            statusText?.contains("Releasing", true) == true || statusText?.contains("Currently", true) == true -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }

        return anime
    }

    private fun parseEpisodeList(document: Document, currentUrl: String): List<SEpisode> {
        val malId = Regex("""anime=(\d+)""").find(currentUrl)?.groupValues?.get(1)
            ?: Regex("""/anime/(\d+)""").find(currentUrl)?.groupValues?.get(1)
            ?: return emptyList()

        var totalEpisodes = document.select(".detail-chip")
            .firstOrNull { it.text().contains("EP ", ignoreCase = true) }
            ?.text()?.replace(Regex("""[^\d]"""), "")?.toIntOrNull()

        if (totalEpisodes == null || totalEpisodes <= 0) {
            val trackerDto = runCatching {
                client.newCall(GET("$baseUrl/api/anime/episodes?id=$malId", headers)).execute().use {
                    it.parseAs<EpisodeTrackerDto>()
                }
            }.getOrNull()
            totalEpisodes = trackerDto?.episodes
        }

        val total = totalEpisodes ?: 1

        val episodes = mutableListOf<SEpisode>()
        for (epNum in total downTo 1) {
            episodes.add(
                SEpisode.create().apply {
                    this.name = "Episode $epNum"
                    this.episode_number = epNum.toFloat()
                    this.url = "/episode?anime=$malId&ep_num=$epNum"
                },
            )
        }

        return episodes
    }

    // ============================== Hosters & Folders ==============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val requestUrl = episode.url
        val malId = Regex("""anime=(\d+)""").find(requestUrl)?.groupValues?.get(1) ?: return emptyList()
        val epNum = Regex("""ep_num=(\d+)""").find(requestUrl)?.groupValues?.get(1) ?: return emptyList()

        return listOf(
            Hoster(hosterName = "MegaPlay", hosterUrl = "megaplay|$malId|$epNum"),
            Hoster(hosterName = "BabaStream", hosterUrl = "babastream|$malId|$epNum"),
            Hoster(hosterName = "Wavy", hosterUrl = "wavy|$malId|$epNum"),
        )
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val parts = hoster.hosterUrl.split("|")
        if (parts.size < 3) return emptyList()

        val provider = parts[0]
        val malId = parts[1]
        val epNum = parts[2]

        val prefAudio = preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT) ?: PREF_AUDIO_DEFAULT
        val types = if (prefAudio.equals("Dub", ignoreCase = true)) {
            listOf("dub", "sub")
        } else {
            listOf("sub", "dub")
        }

        val videos = when (provider) {
            "megaplay" -> types.parallelCatchingFlatMap { type ->
                extractors.extractMegaPlay(malId, epNum, type)
            }

            "babastream" -> types.parallelCatchingFlatMap { type ->
                extractors.extractBabaStream(malId, epNum, type)
            }

            "wavy" -> types.parallelCatchingFlatMap { type ->
                extractors.extractWavy(malId, epNum, type)
            }

            else -> emptyList()
        }

        return videos.sortVideos()
    }

    // ============================== Video Sorting & Preferences ==============================
    override fun List<Video>.sortVideos(): List<Video> {
        val prefServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT
        val prefAudio = preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT) ?: PREF_AUDIO_DEFAULT
        val prefQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT

        return sortedWith(
            compareBy(
                { it.videoTitle.contains(prefServer, true).not() },
                { it.videoTitle.contains(prefAudio, true).not() },
                { it.videoTitle.contains(prefQuality, true).not() },
            ),
        )
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred Server"
            entries = arrayOf("MegaPlay", "BabaStream", "Wavy")
            entryValues = arrayOf("MegaPlay", "BabaStream", "Wavy")
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putString(key, newValue as String).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_AUDIO_KEY
            title = "Preferred Audio"
            entries = arrayOf("Sub", "Dub")
            entryValues = arrayOf("Sub", "Dub")
            setDefaultValue(PREF_AUDIO_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putString(key, newValue as String).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred Quality"
            entries = arrayOf("1080p", "720p", "480p", "360p")
            entryValues = arrayOf("1080", "720", "480", "360")
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putString(key, newValue as String).commit()
            }
        }.also(screen::addPreference)
    }

    override fun getFilterList(): AnimeFilterList = TwoDHiveFilters.FILTER_LIST

    companion object {
        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "MegaPlay"

        private const val PREF_AUDIO_KEY = "pref_audio"
        private const val PREF_AUDIO_DEFAULT = "Sub"

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
    }
}
