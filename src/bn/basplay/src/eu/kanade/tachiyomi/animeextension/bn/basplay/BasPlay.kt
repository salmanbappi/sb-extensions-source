package eu.kanade.tachiyomi.animeextension.bn.basplay

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.net.URLEncoder

@Source
abstract class BasPlay :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val cursorCache = mutableMapOf<Int, String>()

    override suspend fun getPopularAnime(page: Int): AnimesPage = getLatestUpdates(page)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        if (page == 1) {
            cursorCache.clear()
            val doc = client.newCall(GET(baseUrl)).execute().use { it.asJsoup() }
            val cursor = doc.selectFirst("#feedState")?.attr("data-cursor")
            if (cursor != null) cursorCache[2] = cursor
            val items = doc.select("div#dateFeed a.cp-card, div#dateFeed div.date-block a").take(30)
            parseBasAnimeListItems(items, hasNextPage = cursor != null)
        } else {
            val cursor = cursorCache[page] ?: return@withContext AnimesPage(emptyList(), false)
            val url = "$baseUrl/fetch_more.php?cursor=$cursor"
            runCatching {
                client.newCall(GET(url).newBuilder().addHeader("X-Requested-With", "fetch").build()).execute().use { response ->
                    val jsonObject = response.parseAs<JsonObject>()
                    val html = jsonObject["html"]?.jsonPrimitive?.content ?: ""
                    val nextCursor = jsonObject["next_cursor"]?.jsonPrimitive?.contentOrNull
                    if (!nextCursor.isNullOrBlank()) cursorCache[page + 1] = nextCursor
                    val doc = Jsoup.parseBodyFragment(html)
                    val items = doc.select("a.cp-card").take(30)
                    parseBasAnimeListItems(items, hasNextPage = !nextCursor.isNullOrBlank())
                }
            }.getOrDefault(AnimesPage(emptyList(), false))
        }
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        var url: String = if (query.isNotBlank()) {
            "$baseUrl/search.php?q=$query"
        } else {
            var category = ""
            var isTv = false
            filters.forEach { filter ->
                when (filter) {
                    is MovieCategoryFilter -> if (filter.toValue().isNotEmpty()) category = filter.toValue()

                    is TvCategoryFilter -> if (filter.toValue().isNotEmpty()) {
                        category = filter.toValue()
                        isTv = true
                    }

                    else -> {}
                }
            }
            if (isTv) {
                "$baseUrl/tv.php?category=$category"
            } else if (category.isNotEmpty()) {
                "$baseUrl/category.php?category=$category"
            } else {
                baseUrl
            }
        }
        val separator = if (url.contains("?")) "&" else "?"
        url += "${separator}page=$page"
        val doc = client.newCall(GET(url)).execute().use { it.asJsoup() }
        val items = doc.select("div.grid a.cp-card, div.grid a[href^='view.php'], div.grid a[href^='tview.php'], a.cp-card, a[class*='bg-white/5']").take(30)
        val hasNextPage = doc.selectFirst("nav a:contains(Next), nav a[href*='page=${page + 1}']") != null
        parseBasAnimeListItems(items, hasNextPage)
    }

    private fun parseBasAnimeListItems(items: List<Element>, hasNextPage: Boolean): AnimesPage {
        val seenUrls = mutableSetOf<String>()
        val animeList = mutableListOf<SAnime>()
        val episodeRegex = Regex("""^(.*?) S(\d+)E(\d+)""", RegexOption.IGNORE_CASE)
        for (item in items) {
            var url = item.attr("href")
            // title selector robust order
            var title = item.selectFirst("div.cp-title, h2, div.cap, div.cap-title")?.text() ?: item.attr("title") ?: ""
            if (url.isBlank() || title.isBlank()) continue
            val img = item.selectFirst("img")
            val imgSrc = img?.attr("src") ?: img?.attr("data-src")
            val match = episodeRegex.find(title)
            if (match != null) {
                val seriesName = match.groupValues[1].trim()
                try {
                    val encodedName = URLEncoder.encode(seriesName, "UTF-8").replace("+", "%20")
                    url = "tview.php?series=$encodedName"
                    title = seriesName
                } catch (e: Exception) {}
            }
            if (seenUrls.contains(url)) continue
            seenUrls.add(url)
            animeList.add(
                SAnime.create().apply {
                    this.url = url
                    this.title = title
                    this.thumbnail_url = if (imgSrc != null) fixUrl(imgSrc) else null
                },
            )
        }
        return AnimesPage(animeList, hasNextPage)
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

        val doc = withContext(Dispatchers.IO) {
            client.newCall(GET("$baseUrl/${anime.url}")).execute().use { it.asJsoup() }
        }

        val updatedAnime = if (fetchDetails) {
            SAnime.create().apply {
                url = anime.url
                title = anime.title
                thumbnail_url = anime.thumbnail_url
                description = doc.selectFirst("p.leading-relaxed, p.text-slate-800")?.text()
                genre = doc.select("span.chip").joinToString { it.text() }
                status = SAnime.COMPLETED
            }
        } else {
            anime
        }

        val updatedEpisodes = if (fetchEpisodes) {
            parseBasEpisodes(doc, anime)
        } else {
            episodes
        }

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private suspend fun parseBasEpisodes(doc: Document, anime: SAnime): List<SEpisode> {
        val isMovie = anime.url.contains("view.php") && !anime.url.contains("tview.php")
        if (isMovie) {
            val videoLink = doc.selectFirst("a#dlBtn")?.attr("href")
                ?: doc.selectFirst("a.cta, a[href^='player.php']")?.attr("href")
                ?: doc.selectFirst("video source")?.attr("src")
                ?: anime.url
            return listOf(
                SEpisode.create().apply {
                    name = "Play Movie"
                    this.url = videoLink
                    episode_number = 1F
                },
            )
        } else {
            val episodes = mutableListOf<SEpisode>()
            val currentSeasonAttr = doc.selectFirst("select#seasonSelect option[selected]")?.attr("value")
            val currentSeasonVal = currentSeasonAttr?.toIntOrNull() ?: 1

            parseEpisodesFromDoc(doc, episodes, currentSeasonVal)

            val seasonOptions = doc.select("select#seasonSelect option")
            if (seasonOptions.size > 1) {
                val seriesName = doc.selectFirst("h1.sec-title")?.text() ?: "Series"
                val encodedSeries = URLEncoder.encode(seriesName, "UTF-8").replace("+", "%20")

                val otherSeasons = seasonOptions.mapNotNull { opt ->
                    val seasonValAttr = opt.attr("value")
                    val sVal = seasonValAttr.toIntOrNull() ?: 1
                    if (sVal != currentSeasonVal) {
                        "$baseUrl/tview.php?series=$encodedSeries&season=$seasonValAttr" to sVal
                    } else {
                        null
                    }
                }

                if (otherSeasons.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        otherSeasons.map { (url, sVal) ->
                            async {
                                try {
                                    val seasonDoc = client.newCall(GET(url)).execute().use { it.asJsoup() }
                                    synchronized(episodes) {
                                        parseEpisodesFromDoc(seasonDoc, episodes, sVal)
                                    }
                                } catch (_: Exception) {}
                            }
                        }.awaitAll()
                    }
                }
            }
            return episodes.distinctBy { it.url }.sortedByDescending { it.episode_number }
        }
    }

    private fun parseEpisodesFromDoc(doc: Document, targetList: MutableList<SEpisode>, seasonVal: Int) {
        val epItems = doc.select("a.ep-item")
        epItems.forEachIndexed { index, element ->
            val epUrl = element.attr("data-src")
            val epNameRaw = element.selectFirst("div.text-sm")?.text() ?: element.text()
            val epNumAttr = element.attr("data-epnum").toFloatOrNull() ?: (index + 1).toFloat()

            val match = Regex("""S(\d+)E(\d+)""", RegexOption.IGNORE_CASE).find(epNameRaw)
            val finalEpNum = if (match != null) {
                val s = match.groupValues[1].toInt()
                val e = match.groupValues[2].toInt()
                if (s > 1) ((s - 1) * 100 + e).toFloat() else e.toFloat()
            } else {
                if (seasonVal > 1) ((seasonVal - 1) * 100 + epNumAttr.toInt()).toFloat() else epNumAttr
            }

            if (epUrl.isNotBlank()) {
                targetList.add(
                    SEpisode.create().apply {
                        this.name = epNameRaw
                        this.url = if (epUrl.startsWith("http") || epUrl.startsWith("/")) epUrl else "/$epUrl"
                        this.episode_number = finalEpNum
                    },
                )
            }
        }
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = listOf(
        Hoster(hosterName = "Direct", hosterUrl = episode.url),
    )

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        var url = if (hoster.hosterUrl.startsWith("http")) hoster.hosterUrl else fixUrl(hoster.hosterUrl)
        if (url.contains("player.php")) {
            val doc = withContext(Dispatchers.IO) {
                client.newCall(GET(url)).execute().use { it.asJsoup() }
            }
            val videoSrc = doc.selectFirst("video source")?.attr("src")
            if (videoSrc != null) url = fixUrl(videoSrc)
        }
        val encodedUrl = url.replace(" ", "%20").replace("&", "%26")
        return listOf(Video(videoUrl = encodedUrl, videoTitle = "Direct"))
    }

    private fun fixUrl(url: String): String = if (url.startsWith("http")) url else "$baseUrl${if (url.startsWith("/")) "" else "/"}$url"

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("Use only one filter at a time"),
        MovieCategoryFilter(),
        TvCategoryFilter(),
    )

    private open class SelectFilter(name: String, val items: Array<Pair<String, String>>) : AnimeFilter.Select<String>(name, items.map { it.first }.toTypedArray()) {
        fun toValue() = items[state].second
    }

    private class MovieCategoryFilter :
        SelectFilter(
            "Movies",
            arrayOf(
                "None" to "", "Animation" to "Animation", "Bangla" to "Bangla", "Bollywood" to "Bollywood",
                "Hollywood" to "Hollywood", "Chinese" to "Chinese", "Korean" to "Korean",
                "South Indian" to "South+Indian", "Dubbed Movie" to "Dubbed+Movie",
            ),
        )

    private class TvCategoryFilter :
        SelectFilter(
            "TV Shows",
            arrayOf(
                "None" to "", "ANIMATED TV SERIES" to "ANIMATED+TV+SERIES", "ENGLISH TV SERIES" to "ENGLISH+TV+SERIES",
                "HINDI TV SERIES" to "HINDI+TV+SERIES", "BANGLA TV SERIES" to "BANGLA+TV+SERIES",
                "CHINESE TV SERIES" to "CHINESE+TV+SERIES", "JAPANES TV SERIES" to "JAPANES+TV+SERIES",
                "KOREAN TV SERIES" to "KOREAN+TV+SERIES", "TURKISH TV SERIES" to "TURKISH+TV+SERIES", "UNDEFINE" to "UNDEFINE",
            ),
        )

    override fun setupPreferenceScreen(screen: PreferenceScreen) {}
}
