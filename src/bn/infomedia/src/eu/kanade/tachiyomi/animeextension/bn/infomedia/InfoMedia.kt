package eu.kanade.tachiyomi.animeextension.bn.infomedia

import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import extensions.utils.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import uy.kohesive.injekt.injectLazy
import java.net.URLDecoder
import java.net.URLEncoder

@Source
abstract class InfoMedia : AniSource() {

    private val subDir = "/mediaserver"

    override val supportsLatest = true

    private val json: Json by injectLazy()

    private val seriesRegex = Regex("""(.+)\s+S(\d+)E(\d+).*""", RegexOption.IGNORE_CASE)

    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(buildPopularRequest(page)).execute().use { parsePopularResponse(it) }
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(buildLatestRequest(page)).execute().use { parsePopularResponse(it) }
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(buildSearchRequest(page, query, filters)).execute().use { parsePopularResponse(it) }
    }

    private fun buildPopularRequest(page: Int): Request {
        val pagePath = if (page == 1) "" else "page/$page/"
        return GET("$baseUrl$subDir/index.php/categories/movies/$pagePath?orderby=views&order=DESC")
    }

    private fun parsePopularResponse(response: Response): AnimesPage {
        val document = response.asJsoup()
        val elements = document.select("div.post-item")

        val seenTitles = mutableSetOf<String>()
        val animeList = mutableListOf<SAnime>()

        elements.forEach { element ->
            val aTag = element.selectFirst("a.post-permalink") ?: element.selectFirst("a") ?: return@forEach
            val rawTitle = aTag.attr("title").ifEmpty { aTag.text() }.trim()

            val match = seriesRegex.find(rawTitle)
            val displayTitle = if (match != null) match.groupValues[1].trim() else rawTitle

            if (seenTitles.contains(displayTitle)) return@forEach
            seenTitles.add(displayTitle)

            animeList.add(
                SAnime.create().apply {
                    val fullUrl = aTag.attr("abs:href")
                    val path = if (fullUrl.startsWith(baseUrl)) fullUrl.substringAfter(baseUrl) else fullUrl

                    url = if (match != null) {
                        "$path?is_series=true&base_title=${URLEncoder.encode(displayTitle, "UTF-8")}"
                    } else {
                        path
                    }
                    title = displayTitle
                    thumbnail_url = element.selectFirst("img")?.attr("abs:src")
                },
            )
        }

        val grid = document.selectFirst("div.post-grid")
        val maxPages = grid?.attr("data-max-pages")?.toIntOrNull() ?: 1
        val currentPage = grid?.attr("data-page")?.toIntOrNull() ?: 1
        val hasNextPage = currentPage < maxPages || document.selectFirst("a.next, li.next") != null

        return AnimesPage(animeList, hasNextPage)
    }

    private fun buildLatestRequest(page: Int): Request {
        val pagePath = if (page == 1) "" else "page/$page/"
        return GET("$baseUrl$subDir/index.php/categories/movies/$pagePath?orderby=date&order=DESC")
    }

    private fun buildSearchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val pagePath = if (page == 1) "" else "page/$page/"
        return if (query.isNotEmpty()) {
            GET("$baseUrl$subDir/index.php/$pagePath?s=${URLEncoder.encode(query, "UTF-8")}")
        } else {
            val category = filters.filterIsInstance<CategoryFilter>().firstOrNull()?.let {
                categories[it.state].second
            } ?: "categories/movies/"
            GET("$baseUrl$subDir/index.php/$category$pagePath?orderby=date&order=DESC")
        }
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) {
            return SAnimeUpdate(anime, episodes)
        }

        val isSeries = anime.url.contains("is_series=true")
        val updatedAnime = if (fetchDetails) {
            withContext(Dispatchers.IO) {
                client.newCall(GET("$baseUrl${anime.url}")).execute().use { response ->
                    val document = response.asJsoup()
                    SAnime.create().apply {
                        url = anime.url
                        title = document.selectFirst("h1.post-title")?.text() ?: anime.title.ifEmpty { "Unknown" }
                        description = document.select("div.post-content").text()
                        genre = document.select("div.categories a").joinToString { it.text() }
                        status = SAnime.COMPLETED
                        thumbnail_url = document.selectFirst("div.post-thumbnail img")?.attr("abs:src") ?: anime.thumbnail_url
                    }
                }
            }
        } else {
            anime
        }

        val updatedEpisodes = if (fetchEpisodes) {
            if (isSeries) {
                val baseTitle = URLDecoder.decode(anime.url.substringAfter("base_title=").substringBefore("&"), "UTF-8")
                withContext(Dispatchers.IO) {
                    client.newCall(GET("$baseUrl$subDir/index.php/?s=${URLEncoder.encode(baseTitle, "UTF-8")}")).execute().use { response ->
                        val document = response.asJsoup()
                        val elements = document.select("div.post-item")
                        elements.mapIndexed { index, element ->
                            val aTag = element.selectFirst("a.post-permalink") ?: element.selectFirst("a")!!
                            val epTitle = aTag.attr("title").ifEmpty { aTag.text() }.trim()

                            SEpisode.create().apply {
                                name = epTitle
                                val fullUrl = aTag.attr("abs:href")
                                this.url = if (fullUrl.startsWith(baseUrl)) fullUrl.substringAfter(baseUrl) else fullUrl
                                val epMatch = Regex("""E(\d+)""", RegexOption.IGNORE_CASE).find(epTitle)
                                episode_number = epMatch?.groupValues?.get(1)?.toFloatOrNull() ?: (elements.size - index).toFloat()
                            }
                        }.sortedByDescending { it.episode_number }
                    }
                }
            } else {
                listOf(
                    SEpisode.create().apply {
                        name = "Full Movie"
                        episode_number = 1f
                        this.url = anime.url
                    },
                )
            }
        } else {
            episodes
        }

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(hosterName = "Stream", hosterUrl = episode.url),
    )

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val document = client.newCall(GET("$baseUrl${hoster.hosterUrl}")).execute().use { it.asJsoup() }
        parseVideoList(document)
    }

    private fun parseVideoList(document: Document): List<Video> {
        val videoList = mutableListOf<Video>()

        document.select("video-js").forEach { videoTag ->
            val settingsJson = videoTag.attr("data-settings")
            if (settingsJson.isNotEmpty()) {
                try {
                    val settings = json.parseToJsonElement(settingsJson).jsonObject
                    val sources = settings["sources"]?.jsonArray
                    sources?.forEach { source ->
                        var src = source.jsonObject["src"]?.jsonPrimitive?.contentOrNull
                        if (src != null) {
                            if (src.startsWith("/")) {
                                src = "$baseUrl$src"
                            }
                            videoList.add(Video(videoUrl = src, videoTitle = "Stream"))
                        }
                    }
                } catch (e: Exception) {}
            }
        }

        if (videoList.isEmpty()) {
            document.select("iframe").forEach { iframe ->
                val src = iframe.attr("abs:src")
                if (src.contains("embed")) {
                    // Possible internal player
                }
            }
        }

        return videoList
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        CategoryFilter(),
    )

    private class CategoryFilter :
        AnimeFilter.Select<String>(
            "Category",
            categories.map { it.first }.toTypedArray(),
        )

    companion object {
        private val categories = listOf(
            "Movies (All)" to "categories/movies/",
            "English" to "categories/movies/english/",
            "Hindi Movies" to "categories/movies/hindi-movies/",
            "South Indian (Hindi Dub)" to "categories/movies/southindianhindi-dubbed/",
            "Animated" to "categories/movies/animated/",
            "Bangla Kolkata" to "categories/movies/bangla-kolkata/",
            "Bangla BD" to "categories/movies/banglabd/",
            "Korean" to "categories/movies/korean/",
            "Chinese" to "categories/movies/chiness-movie/",
            "Pakistani" to "categories/movies/pakistani/",
            "Punjabi" to "categories/movies/punjabi/",
            "4K" to "categories/movies/4k/",
            "3D" to "categories/movies/3d/",
            "Documentaries" to "categories/movies/documentaried/",
            "TV Shows" to "categories/tv-show/",
            "Bangla Drama" to "categories/tv-show/bangla-drama/",
            "English Drama" to "categories/tv-show/english-drama/",
            "Hindi Drama" to "categories/tv-show/hindi-drama/",
            "Kids Cartoon" to "categories/kids/cartoon/",
            "Kids Science" to "categories/kids/science/",
            "Kids E-Book" to "categories/kids/e-book/",
        )
    }
}
