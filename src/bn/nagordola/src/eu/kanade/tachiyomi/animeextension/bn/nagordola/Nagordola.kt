package eu.kanade.tachiyomi.animeextension.bn.nagordola

import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.POST
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import uy.kohesive.injekt.injectLazy

@OptIn(ExperimentalSerializationApi::class)
@Source
abstract class Nagordola :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = this
        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .dispatcher(
            okhttp3.Dispatcher().apply {
                maxRequests = 100
                maxRequestsPerHost = 100
            },
        )

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        androidx.preference.ListPreference(screen.context).apply {
            key = PREF_POSTER_SOURCE
            title = "Poster Source"
            entries = arrayOf("OMDb", "TMDb")
            entryValues = arrayOf("omdb", "tmdb")
            summary = "%s"
            setDefaultValue("tmdb")
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_TMDB_API_KEY
            title = "TMDb API Key"
            summary = "Used for TMDb posters. Get one at themoviedb.org"
            setDefaultValue("")
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_OMDB_API_KEY
            title = "OMDb API Key"
            summary = "Used for OMDb posters. Get one at omdbapi.com"
            setDefaultValue("")
        }.also(screen::addPreference)
    }

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$baseUrl/")
        .add("Accept", "application/json, text/plain, */*")

    private val enrichmentSemaphore = kotlinx.coroutines.sync.Semaphore(10)

    private suspend fun enrichAnimes(animes: List<SAnime>) {
        val source = preferences.getString(PREF_POSTER_SOURCE, "tmdb")
        if (source != "tmdb") return

        val apiKey = preferences.getString(PREF_TMDB_API_KEY, "") ?: ""
        if (apiKey.isBlank()) return

        kotlinx.coroutines.withTimeoutOrNull(3000) {
            coroutineScope {
                animes.map { anime ->
                    async {
                        enrichmentSemaphore.withPermit {
                            fetchPosterFromTMDb(anime, apiKey)
                        }
                    }
                }.awaitAll()
            }
        }
    }

    private suspend fun fetchPoster(anime: SAnime, apiKey: String) {
        val cacheKey = "poster_omdb_${anime.title.hashCode()}"
        val cachedPoster = preferences.getString(cacheKey, null)

        if (cachedPoster != null) {
            anime.thumbnail_url = cachedPoster
            return
        }

        try {
            val cleanTitle = anime.title.replace(Regex("""\(?\d{4}\)?"""), "").trim()
            val url = "https://www.omdbapi.com/?apikey=$apiKey&t=${java.net.URLEncoder.encode(cleanTitle, "UTF-8")}"
            val omdb = withContext(Dispatchers.IO) {
                client.newCall(eu.kanade.tachiyomi.network.GET(url)).execute().use { it.parseAs<OMDbResponse>() }
            }

            if (omdb.Response == "True" && !omdb.Poster.isNullOrBlank() && omdb.Poster != "N/A") {
                anime.thumbnail_url = omdb.Poster
                preferences.edit().putString(cacheKey, omdb.Poster).apply()
            }
        } catch (_: Exception) {
        }
    }

    private suspend fun fetchPosterFromTMDb(anime: SAnime, apiKey: String) {
        val cacheKey = "poster_tmdb_${anime.title.hashCode()}"
        val cachedPoster = preferences.getString(cacheKey, null)

        if (cachedPoster != null) {
            anime.thumbnail_url = cachedPoster
            return
        }

        try {
            val cleanTitle = anime.title.replace(Regex("""\(?\d{4}\)?"""), "").trim()
            val url = "https://api.themoviedb.org/3/search/multi?api_key=$apiKey&query=${java.net.URLEncoder.encode(cleanTitle, "UTF-8")}"
            val tmdb = withContext(Dispatchers.IO) {
                client.newCall(eu.kanade.tachiyomi.network.GET(url)).execute().use { it.parseAs<TMDbResponse>() }
            }

            val posterPath = tmdb.results?.firstOrNull()?.poster_path
            if (!posterPath.isNullOrBlank()) {
                val posterUrl = "https://image.tmdb.org/t/p/w500$posterPath"
                anime.thumbnail_url = posterUrl
                preferences.edit().putString(cacheKey, posterUrl).apply()
            }
        } catch (_: Exception) {
        }
    }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(buildSearchRequest(page, "", getFilterList())).execute().use { parseSearchResponse(it) }
    }.also { enrichAnimes(it.animes) }

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val payload = buildJsonObject {
            put("path", "/movies/movies-english")
            put("page", page)
            put("per_page", 30)
            put("sort", "modified")
            put("order_by", "modified")
            put("reverse", true)
        }
        val req = POST("$baseUrl/api/fs/list", headers, payload.toString().toRequestBody(JSON_MEDIA_TYPE))
        return withContext(Dispatchers.IO) {
            client.newCall(req).execute().use { parseSearchResponse(it) }
        }.also { enrichAnimes(it.animes) }
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val request = if (query.isNotEmpty()) {
            val payload = buildJsonObject {
                put("parent", "/")
                put("keywords", query)
                put("scope", 0)
                put("page", page)
                put("per_page", 30)
            }
            POST("$baseUrl/api/fs/search", headers, payload.toString().toRequestBody(JSON_MEDIA_TYPE))
        } else {
            buildSearchRequest(page, query, filters)
        }
        return withContext(Dispatchers.IO) {
            client.newCall(request).execute().use { parseSearchResponse(it) }
        }.also { enrichAnimes(it.animes) }
    }

    private fun buildSearchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val filterPath = filters.filterIsInstance<CategoryFilter>().firstOrNull()?.let {
            categories[it.state].path
        } ?: "/movies/movies-english"

        val payload = buildJsonObject {
            put("path", filterPath)
            put("page", page)
            put("per_page", 30)
        }
        return POST("$baseUrl/api/fs/list", headers, payload.toString().toRequestBody(JSON_MEDIA_TYPE))
    }

    private fun parseSearchResponse(response: Response): AnimesPage {
        val body = response.body.string()
        if (response.request.url.encodedPath.endsWith("search")) {
            val res = json.decodeFromString<AListResponse<AListSearchResponse>>(body)
            val animeList = res.data?.content?.filter { it.is_dir == true && !it.name.isNullOrBlank() }?.map {
                SAnime.create().apply {
                    title = it.name.orEmpty()
                    url = "${it.parent.orEmpty()}/${it.name.orEmpty()}".replace("//", "/")
                }
            } ?: emptyList()
            return AnimesPage(animeList, false)
        } else {
            val res = json.decodeFromString<AListResponse<AListListResponse>>(body)
            val currentPath = json.decodeFromString<AListPathPayload>(response.request.body.bodyString()).path
            val animeList = res.data?.content?.filter { it.is_dir == true && !it.name.isNullOrBlank() }?.map {
                SAnime.create().apply {
                    title = it.name.orEmpty()
                    url = "$currentPath/${it.name.orEmpty()}".replace("//", "/")
                }
            } ?: emptyList()
            return AnimesPage(animeList, (res.data?.total ?: 0) > PAGE_LIMIT * 30) // Simplified pagination check
        }
    }

    private fun RequestBody?.bodyString(): String {
        val buffer = okio.Buffer()
        this?.writeTo(buffer)
        return buffer.readUtf8()
    }

    @Serializable
    private data class AListPathPayload(val path: String)

    // =========================== Anime Details & Episodes ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val updatedAnime = if (fetchDetails) {
            val copy = SAnime.create().apply {
                url = anime.url
                title = anime.title
                thumbnail_url = anime.thumbnail_url
            }
            val source = preferences.getString(PREF_POSTER_SOURCE, "tmdb")
            if (source == "omdb") {
                val apiKey = preferences.getString(PREF_OMDB_API_KEY, "") ?: ""
                if (apiKey.isNotBlank()) fetchPoster(copy, apiKey)
            } else {
                val apiKey = preferences.getString(PREF_TMDB_API_KEY, "5cd49aeaf94161b1e7badb23820f6ea9") ?: "5cd49aeaf94161b1e7badb23820f6ea9"
                if (apiKey.isNotBlank()) fetchPosterFromTMDb(copy, apiKey)
            }
            copy
        } else {
            anime
        }

        val updatedEpisodes = if (fetchEpisodes) {
            val epList = mutableListOf<SEpisode>()
            parseDirectory(anime.url, epList, 0)
            epList.distinctBy { it.url }.sortedBy { it.name }.reversed()
        } else {
            episodes
        }

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private suspend fun parseDirectory(path: String, episodes: MutableList<SEpisode>, depth: Int) {
        if (depth > 3) return // Depth limit to prevent infinite loops

        val payload = buildJsonObject {
            put("path", path)
        }
        val request = POST("$baseUrl/api/fs/list", headers, payload.toString().toRequestBody(JSON_MEDIA_TYPE))
        val body = withContext(Dispatchers.IO) {
            client.newCall(request).execute().use { it.body.string() }
        }
        val res = json.decodeFromString<AListResponse<AListListResponse>>(body)

        res.data?.content?.forEach { file ->
            val fileName = file.name ?: return@forEach
            if (file.is_dir == true) {
                parseDirectory("$path/$fileName", episodes, depth + 1)
            } else if (isVideoFile(fileName)) {
                episodes.add(
                    SEpisode.create().apply {
                        name = fileName
                        url = "$path/$fileName".replace("//", "/")
                        episode_number = parseEpisodeNumber(fileName)
                    },
                )
            }
        }
    }

    private fun parseEpisodeNumber(name: String): Float = fileNameRegex.find(name)?.groupValues?.get(1)?.toFloatOrNull()
        ?: fallbackNumberRegex.find(name)?.groupValues?.get(1)?.toFloatOrNull()
        ?: -1f

    private val fileNameRegex = Regex("""(?i)(?:s\d+e|e|part|ep|episode|第)\s?(\d+)""", RegexOption.IGNORE_CASE)
    private val fallbackNumberRegex = Regex("""(\d+)""")

    private fun isVideoFile(fileName: String): Boolean = fileName.lowercase().let {
        it.endsWith(".mp4") || it.endsWith(".mkv") || it.endsWith(".avi") || it.endsWith(".webm")
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(hosterName = "Direct", hosterUrl = episode.url),
    )

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val payload = buildJsonObject {
            put("path", hoster.hosterUrl)
        }
        val request = POST("$baseUrl/api/fs/get", headers, payload.toString().toRequestBody(JSON_MEDIA_TYPE))
        val body = client.newCall(request).execute().use { it.body.string() }
        val res = json.decodeFromString<AListResponse<AListGetFile>>(body)
        val videoUrl = res.data?.raw_url ?: return@withContext emptyList()
        listOf(Video(videoUrl = videoUrl, videoTitle = "Direct"))
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        CategoryFilter(categories.map { it.name }.toTypedArray()),
    )

    private class CategoryFilter(categories: Array<String>) : AnimeFilter.Select<String>("Category", categories)

    private data class Category(val name: String, val path: String)

    private val categories = listOf(
        Category("Movies: English", "/movies/movies-english"),
        Category("Movies: Hindi", "/movies/movies-hindi"),
        Category("Movies: Hindi Dubbed", "/movies/movies-hindi-dubbed"),
        Category("Movies: Animation", "/movies/animations-english"),
        Category("Movies: Asian", "/movies/movies-asian"),
        Category("Movies: Bangla", "/movies/movies-bangla"),
        Category("Movies: Foreign", "/movies/movies-foreign"),
        Category("Movies: Korean", "/movies/movies-korean"),
        Category("Movies: Malayalam", "/movies/movies-malayalam"),
        Category("Movies: Tamil", "/movies/movies-tamil"),
        Category("Movies: Telugu", "/movies/movies-telugu"),
        Category("TV Shows: English", "/tv-series/tvshows-english"),
        Category("TV Shows: Hindi", "/tv-series/tvshows-hindi"),
        Category("TV Shows: Hindi Dubbed", "/tv-series/tvshows-hindi-dubbed"),
        Category("TV Shows: Bangla", "/tv-series/tvshows-bangla"),
        Category("TV Shows: Korean", "/tv-series/tvshows-korean"),
        Category("TV Shows: Foreign", "/tv-series/tvshows-foreign"),
        Category("Anime: TV Shows", "/anime/tvshows-anime"),
        Category("Anime: Movies", "/anime/movies-anime"),
    )

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val PAGE_LIMIT = 1 // Simplified
        private const val PREF_OMDB_API_KEY = "omdb_api_key"
        private const val PREF_TMDB_API_KEY = "tmdb_api_key"
        private const val PREF_POSTER_SOURCE = "poster_source"
    }
}

@Serializable
data class OMDbResponse(
    val Response: String? = null,
    val Poster: String? = null,
    val Error: String? = null,
)

@Serializable
data class TMDbResponse(
    val results: List<TMDbResult>? = null,
)

@Serializable
data class TMDbResult(
    val poster_path: String? = null,
)

@Serializable
data class AListResponse<T>(
    val code: Int? = null,
    val message: String? = null,
    val data: T? = null,
)

@Serializable
data class AListFile(
    val name: String? = null,
    val size: Long? = null,
    val is_dir: Boolean? = null,
    val thumb: String = "",
)

@Serializable
data class AListListResponse(val content: List<AListFile>? = emptyList(), val total: Int = 0)

@Serializable
data class AListSearchFile(
    val parent: String? = null,
    val name: String? = null,
    val is_dir: Boolean? = null,
)

@Serializable
data class AListSearchResponse(val content: List<AListSearchFile>? = emptyList(), val total: Int = 0)

@Serializable
data class AListGetFile(
    val raw_url: String? = null,
)
