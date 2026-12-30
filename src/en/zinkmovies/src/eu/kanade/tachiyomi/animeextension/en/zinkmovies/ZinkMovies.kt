package eu.kanade.tachiyomi.animeextension.en.zinkmovies

import androidx.preference.PreferenceScreen
import android.util.Base64
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.interceptor.rateLimit
import extensions.utils.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import uy.kohesive.injekt.injectLazy
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

@Source
abstract class ZinkMovies :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    @Volatile
    private var gofileGuestToken: String? = null

    @Volatile
    private var gofileTokenFailedAt: Long = 0L

    @Volatile
    private var gofileContentsBlockedAt: Long = 0L
    private val gofileTokenLock = Any()

    private data class SearchHit(val name: String, val url: String)

    private val tboxStreamInterceptor: StreamInterceptor = TboxStreamInterceptor({ client }, { headers })
    override val streamInterceptors: List<StreamInterceptor> = listOf(tboxStreamInterceptor)

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 4, period = 1.seconds)

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        val url = if (page > 1) "$baseUrl/category/trending-movies/page/$page/" else "$baseUrl/category/trending-movies/"
        client.newCall(GET(url, headers)).execute().use { parseAnimeListPage(it, page) }
    }

    // ============================== Latest ================================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        val url = if (page > 1) "$baseUrl/page/$page/" else "$baseUrl/"
        client.newCall(GET(url, headers)).execute().use { parseAnimeListPage(it, page) }
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        if (query.isNotBlank()) {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            val url = if (page > 1) "$baseUrl/page/$page/?s=$encodedQuery" else "$baseUrl/?s=$encodedQuery"
            return@withContext client.newCall(GET(url, headers)).execute().use { parseAnimeListPage(it, page) }
        }

        var categoryPath = ""
        for (filter in filters) {
            when (filter) {
                is Filters.CategoryFilter -> {
                    if (!filter.isDefault()) {
                        categoryPath = filter.toUriPart()
                    }
                }

                else -> {}
            }
        }

        val url = when {
            categoryPath.isBlank() && page > 1 -> "$baseUrl/page/$page/"
            categoryPath.isBlank() -> "$baseUrl/"
            page > 1 -> "$baseUrl/$categoryPath/page/$page/"
            else -> "$baseUrl/$categoryPath/"
        }
        client.newCall(GET(url, headers)).execute().use { parseAnimeListPage(it, page) }
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Text search ignores filter selections"),
        Filters.CategoryFilter(),
    )

    private fun parseAnimeListPage(response: Response, page: Int): AnimesPage {
        val doc = response.asJsoup()

        // Current theme: poster cards inside .movies-grid
        val cards = doc.select(".movies-grid a[href]")
            .filter { it.selectFirst(".poster-card") != null }
            .mapNotNull { linkEl ->
                val card = linkEl.selectFirst(".poster-card") ?: return@mapNotNull null
                val href = linkEl.attr("href").trim()
                if (href.isBlank() || href.startsWith("javascript") || href == "$baseUrl/" || href.contains("#")) {
                    return@mapNotNull null
                }

                val imgEl = card.selectFirst(".poster-image img, img")
                val imgUrl = imgEl?.attr("data-lazy-src")?.takeIf { it.isNotBlank() }
                    ?: imgEl?.attr("data-src")?.takeIf { it.isNotBlank() }
                    ?: imgEl?.attr("abs:src")?.takeIf { it.isNotBlank() }
                    ?: imgEl?.attr("src")

                val rawTitle = card.selectFirst(".poster-title")?.text()?.takeIf { it.isNotBlank() }
                    ?: imgEl?.attr("alt")?.takeIf { it.isNotBlank() }
                    ?: linkEl.attr("title").takeIf { it.isNotBlank() }
                    ?: linkEl.text()

                SAnime.create().apply {
                    title = cleanAnimeTitle(rawTitle)
                    setUrlWithoutDomain(href)
                    thumbnail_url = imgUrl
                    fetch_type = FetchType.Episodes
                }
            }

        if (cards.isNotEmpty() || doc.selectFirst(".movies-grid") != null) {
            return AnimesPage(cards, hasNextPage(doc, page))
        }

        // Legacy theme fallback
        val animeList = doc.select("article.item, div.items article, article[id^=post-]").mapNotNull { element ->
            val linkEl = element.selectFirst("div.poster a, .data h3 a, h3 a, a") ?: return@mapNotNull null
            val href = linkEl.attr("href")
            if (href.isBlank() || href == "$baseUrl/" || href.contains("#")) return@mapNotNull null

            val imgEl = element.selectFirst("div.poster img, img")
            val imgUrl = imgEl?.attr("data-lazy-src")?.ifEmpty { imgEl.attr("abs:src").ifEmpty { imgEl.attr("src") } }

            val rawTitle = imgEl?.attr("alt")?.ifEmpty { linkEl.text() } ?: linkEl.text()
            val cleanTitle = cleanAnimeTitle(rawTitle)

            SAnime.create().apply {
                title = cleanTitle
                setUrlWithoutDomain(href)
                thumbnail_url = imgUrl
                fetch_type = FetchType.Episodes
            }
        }

        return AnimesPage(animeList, hasNextPage(doc, page))
    }

    private fun hasNextPage(doc: Document, page: Int): Boolean {
        if (doc.selectFirst("a.page-btn.next-btn, nav.pagination a.next-btn, .pagination a.next-btn") != null) {
            return true
        }
        if (doc.select("a.page-num").any { it.text().trim() == "${page + 1}" }) {
            return true
        }
        return doc.select(".horizontal-pagination a.next-page, .pagination a.next-page, a.next-page, .page-numbers a:contains(${page + 1})").isNotEmpty()
    }

    private fun cleanAnimeTitle(title: String): String = title
        .replace(Regex("""\s*\{[^}]*\}"""), "")
        .replace(Regex("""(?i)\s*\[[^\]]*\].*$"""), "")
        .replace(Regex("""(?i)\s*\((?:S\d+|Complete|Ep\s*\d+|Episode\s*\d+)[^)]*\).*$"""), "")
        .replace(Regex("""(?i)\s*(?:HQ[- ]?HDTC|HQ[- ]?HDTS).*$"""), "")
        .replace(Regex("""\s*(Dual Audio|Multi Audio|Hindi Dubbed|Hindi Movie|CR WEB-DL|WEB-DL|BluRay|HDTC|ESubs|MSubs|NF|Hollywood|Bollywood).*""", RegexOption.IGNORE_CASE), "")
        .replace(Regex("""(?i)\s*ZinkMovies(\.org|\.mobi)?"""), "")
        .replace(Regex("""(?i)^\s*Download\s+"""), "")
        .replace(Regex("""[\s\-–|]+$"""), "")
        .trim()
        .ifEmpty { title.trim() }

    // =========================== Anime Details & Episodes ============================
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
            client.newCall(GET("$baseUrl${anime.url}", headers)).execute().use { it.asJsoup() }
        }

        val updatedAnime = if (fetchDetails) parseAnimeDetails(doc, anime) else anime
        val updatedEpisodes = if (fetchEpisodes) withContext(Dispatchers.IO) { parseEpisodeList(doc, anime) } else episodes
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun parseAnimeDetails(doc: Document, anime: SAnime): SAnime {
        val root = doc.selectFirst("article.post-content") ?: doc
        val rawTitle = root.selectFirst(
            "h1.post-title, .post-header h1, .sheader h1, .data h1, .post-title h1, h1:not(.text-logo), .entry-title",
        )?.text() ?: anime.title
        val posterEl = root.selectFirst(
            "img[alt=Poster], img[alt=poster], img.md-scraped-img, .sheader .poster img, div.poster img, img[itemprop=image]",
        )
        val posterUrl = posterEl?.attr("data-lazy-src")?.takeIf { it.isNotBlank() }
            ?: posterEl?.attr("data-src")?.takeIf { it.isNotBlank() }
            ?: posterEl?.attr("abs:src")?.takeIf { it.isNotBlank() }
            ?: posterEl?.attr("src")

        val infoLines = root.select("strong").map { it.text().trim() }
        fun infoValue(label: String): String? = infoLines.firstOrNull { it.contains(label, ignoreCase = true) }

        val score = infoValue("IMDb Rating")?.let {
            Regex("""([0-9]+(?:\.[0-9]+)?)\s*/\s*10""").find(it)?.groupValues?.get(1)?.toDoubleOrNull()
        }
        val genreInfo = infoValue("Genre")
            ?.let { Regex("""(?i)Genre\s*:?-?\s*(.+)$""").find(it)?.groupValues?.get(1)?.trim() }
            .orEmpty()
        val country = infoValue("Country")
            ?.let { Regex("""(?i)Country\s*:?-?\s*(.+)$""").find(it)?.groupValues?.get(1)?.trim() }
            .orEmpty()
        val releaseDate = root.selectFirst("span.post-date, .post-date, span.date, span[itemprop=dateCreated]")
            ?.text()
            ?.trim()
            .orEmpty()

        val storylineHeading = root.select("h1, h2, h3, h4, h5").firstOrNull {
            it.text().contains("Storyline", ignoreCase = true)
        }
        var storylineEl: Element? = storylineHeading?.nextElementSibling()
        while (storylineEl != null && (storylineEl.tagName() == "hr" || storylineEl.text().isBlank())) {
            storylineEl = storylineEl.nextElementSibling()
        }
        val synopsis = (storylineEl?.text() ?: root.selectFirst("div.wp-content, div[itemprop=description], #info .wp-content")?.text())
            .orEmpty()
            .substringBefore("Multi Audio")
            .substringBefore("Dual Audio")
            .substringBefore("Download")
            .trim()

        val genreText = root.select("div.post-categories a.category-tag, div.post-categories a, div.sgeneros a, .genres a")
            .map { it.text().trim() }
            .filter { it.isNotBlank() }
            .distinct()
            .joinToString()
            .ifBlank { genreInfo }

        return anime.apply {
            title = cleanAnimeTitle(rawTitle)
            thumbnail_url = posterUrl ?: anime.thumbnail_url
            genre = genreText
            status = SAnime.COMPLETED

            description = buildString {
                if (score != null && score > 0.0) {
                    val full = (score / 2).toInt().coerceIn(0, 5)
                    append("${"★".repeat(full)}${"☆".repeat(5 - full)} ${"%.2f".format(score)}\n\n")
                }
                if (synopsis.isNotBlank()) append("$synopsis\n\n")
                if (releaseDate.isNotBlank()) append("Updated: $releaseDate\n")
                if (country.isNotBlank()) append("Country: $country\n")
            }.trim()
        }
    }

    // ============================== Episodes ==============================
    private suspend fun parseEpisodeList(doc: Document, anime: SAnime): List<SEpisode> {
        val pageTitle = doc.selectFirst(
            "h1.post-title, .post-header h1, .sheader h1, .data h1, h1:not(.text-logo), .entry-title",
        )?.text() ?: doc.title()
        val seasonNum = Regex("""(?i)Season\s*0*(\d+)""").find(pageTitle)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""(?i)\(S0*(\d+)\b""").find(pageTitle)?.groupValues?.get(1)?.toIntOrNull()
            ?: 1

        // 0. Current theme: file-dl gateway buttons
        val fileDlButtons = doc.select("a.file-dl-btn[href], a[href*=/file-dl/]")
            .mapNotNull { btn ->
                val href = btn.attr("abs:href").ifEmpty { btn.attr("href") }
                if (href.isBlank()) null else btn.text().trim() to href
            }
            .distinctBy { it.second }

        if (fileDlButtons.isNotEmpty()) {
            val episodeMode = fileDlButtons.any { it.first.contains("Single Episode", ignoreCase = true) } ||
                (pageTitle.contains("Season", ignoreCase = true) && !pageTitle.contains("Full Movie", ignoreCase = true))

            if (episodeMode) {
                val episodeNumbers = fileDlButtons.parallelCatchingFlatMap { (_, href) ->
                    val lsDoc = client.newCall(GET(href, headers)).execute().use { it.asJsoup() }
                    lsDoc.select(".ep-download-box").mapNotNull { box ->
                        Regex("""(?i)Episode\s*0*(\d+)""").find(box.text())?.groupValues?.get(1)?.toIntOrNull()
                    }
                }.toSortedSet()

                if (episodeNumbers.isNotEmpty()) {
                    return episodeNumbers.map { epNum ->
                        SEpisode.create().apply {
                            name = "Episode $epNum"
                            setUrlWithoutDomain("${anime.url}#season=$seasonNum&ep=$epNum")
                            episode_number = epNum.toFloat()
                        }
                    }
                }
            }

            return listOf(
                SEpisode.create().apply {
                    name = "Full Movie"
                    setUrlWithoutDomain("${anime.url}#movie")
                    episode_number = 1f
                },
            )
        }

        // Older template: quality buttons resolve through HubCloud's search API
        val searchRecoverButtons = doc.select("a[href*=search-recover.php]")
            .mapNotNull { btn ->
                val href = btn.attr("abs:href").ifEmpty { btn.attr("href") }
                if (href.isBlank()) null else btn.text().trim() to href
            }
            .distinctBy { it.second }

        if (searchRecoverButtons.isNotEmpty()) {
            val episodeMode = searchRecoverButtons.any { it.first.contains("Single Epis", ignoreCase = true) } ||
                (pageTitle.contains("Season", ignoreCase = true) && !pageTitle.contains("Full Movie", ignoreCase = true))
            if (episodeMode) {
                val episodeButtons = searchRecoverButtons
                    .filter { it.first.contains("Single Epis", ignoreCase = true) }
                    .ifEmpty { searchRecoverButtons.filter { !it.first.contains("Zip", ignoreCase = true) } }
                    .distinctBy { searchRecoverKey(it.second) }
                val hits = episodeButtons.parallelCatchingFlatMap { (_, href) ->
                    resolveSearchRecoverHits(href, allPages = true)
                }
                val episodes = parseSearchRecoverEpisodes(
                    hits,
                    seasonNum,
                    seasonRangeFromTitle(pageTitle),
                    anime,
                )
                if (episodes.isNotEmpty()) return episodes
            }

            return listOf(
                SEpisode.create().apply {
                    name = "Full Movie"
                    setUrlWithoutDomain("${anime.url}#movie")
                    episode_number = 1f
                },
            )
        }

        // mdrive archive template (e.g. Signal): EP labels inside archive pages
        val mdriveButtons = doc.select("a[href*=mdrive.lol/archive/]")
            .mapNotNull { btn ->
                val href = btn.attr("abs:href").ifEmpty { btn.attr("href") }
                if (href.isBlank()) null else btn.text().trim() to href
            }
            .distinctBy { it.second }

        if (mdriveButtons.isNotEmpty()) {
            val episodeMode = mdriveButtons.any { it.first.contains("Single Epis", ignoreCase = true) } ||
                (pageTitle.contains("Season", ignoreCase = true) && !pageTitle.contains("Full Movie", ignoreCase = true))
            if (episodeMode) {
                val pairs = mutableSetOf<Pair<Int, Int>>()
                mdriveButtons
                    .filter { !it.first.contains("Zip", ignoreCase = true) }
                    .parallelCatchingFlatMap { (_, href) ->
                        val archive = client.newCall(GET(href, headers)).execute().use { it.asJsoup() }
                        val archiveTitle = archive.selectFirst("h1.entry-title, h1")?.text() ?: archive.title()
                        val archiveSeason = Regex("""(?i)Season\s*0*(\d+)""").find(archiveTitle)
                            ?.groupValues?.get(1)?.toIntOrNull() ?: seasonNum
                        archive.select("h5").mapNotNull { h ->
                            val ep = Regex("""(?i)^\s*EP\s*0*(\d+)""").find(h.text())
                                ?.groupValues?.get(1)?.toIntOrNull()
                            if (ep == null) null else archiveSeason to ep
                        }
                    }.forEach { pairs.add(it) }
                if (pairs.isNotEmpty()) return episodesFromPairs(pairs, anime)
            }
            return listOf(
                SEpisode.create().apply {
                    name = "Full Movie"
                    setUrlWithoutDomain("${anime.url}#movie")
                    episode_number = 1f
                },
            )
        }

        // 1. Legacy LinkStore batch buttons (TV Series)
        val linkStoreButtons = doc.select("a[href*=linkstore.zinkcloud.net], a[href*=linkstore.]")

        if (linkStoreButtons.isNotEmpty()) {
            // Deduplicate to fetch 1 linkstore page per unique season
            val seasonBatchMap = mutableMapOf<Int, String>()
            linkStoreButtons.forEach { btn ->
                val seasonNum = Regex("""(?i)Season\s*0*(\d+)""").find(btn.text())?.groupValues?.get(1)?.toIntOrNull() ?: 1
                val href = btn.attr("href")
                if (href.isNotBlank() && seasonNum !in seasonBatchMap) {
                    seasonBatchMap[seasonNum] = href
                }
            }

            val totalSeasons = seasonBatchMap.size
            val episodes = mutableListOf<SEpisode>()

            seasonBatchMap.entries.forEach { (seasonNum, linkStoreUrl) ->
                runCatching {
                    val lsDoc = client.newCall(GET(linkStoreUrl, headers)).execute().use { it.asJsoup() }
                    val seasonEpNums = mutableSetOf<Int>()

                    lsDoc.select("a[href*=/file/]").forEach { epLink ->
                        val epText = epLink.text().trim()
                        if (epText.contains("Zip", ignoreCase = true)) return@forEach

                        val epNum = Regex("""(?i)EPISODE\s*-\s*0*(\d+)""").find(epText)?.groupValues?.get(1)?.toIntOrNull()
                            ?: Regex("""(?i)E0*(\d+)""").find(epText)?.groupValues?.get(1)?.toIntOrNull()
                            ?: return@forEach

                        seasonEpNums.add(epNum)
                    }

                    seasonEpNums.sorted().forEach { epNum ->
                        val epName = if (totalSeasons > 1) {
                            "Season $seasonNum - Episode $epNum"
                        } else {
                            "Episode $epNum"
                        }

                        episodes.add(
                            SEpisode.create().apply {
                                name = epName
                                setUrlWithoutDomain("${anime.url}#season=$seasonNum&ep=$epNum")
                                episode_number = if (totalSeasons > 1) {
                                    ((seasonNum - 1) * 100 + epNum).toFloat()
                                } else {
                                    epNum.toFloat()
                                }
                            },
                        )
                    }
                }
            }

            if (episodes.isNotEmpty()) {
                return episodes.reversed()
            }
        }

        // 2. Check for Movie File Buttons / DooPlay Link Tables / LinkStore Movie Pages
        val hasMovieButtons = doc.select("a[href*=/file/], div.movie-button-container a, a.movie-simple-button, #download .links_table tr, .links_table tr, a[href*=/links/], a[href*=linkstore]").isNotEmpty()
        if (hasMovieButtons) {
            return listOf(
                SEpisode.create().apply {
                    name = "Full Movie"
                    setUrlWithoutDomain("${anime.url}#movie")
                    episode_number = 1f
                },
            )
        }

        return emptyList()
    }

    // ============================ Video Links & Hosters ===================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val excludedServers = preferences.getStringSet(PREF_EXCLUDE_SERVERS_KEY, emptySet()) ?: emptySet()
        val prefServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT

        val rawUrl = if (episode.url.startsWith("http")) episode.url else "$baseUrl${episode.url}"
        val baseAnimePath = rawUrl.substringBefore("#")
        val isMovie = episode.url.contains("#movie") || !episode.url.contains("ep=")
        val targetSeason = Regex("""season=(\d+)""").find(episode.url)?.groupValues?.get(1)?.toIntOrNull() ?: 1
        val targetEp = Regex("""ep=(\d+)""").find(episode.url)?.groupValues?.get(1)?.toIntOrNull() ?: 1

        val doc = withContext(Dispatchers.IO) {
            client.newCall(GET(baseAnimePath, headers)).execute().use { it.asJsoup() }
        }

        val serverMap = mutableMapOf<String, MutableList<Pair<String, String>>>()
        fun addServerEntry(quality: String, serverName: String, url: String) {
            if (serverName in excludedServers) return
            synchronized(serverMap) {
                val list = serverMap.getOrPut(serverName) { mutableListOf() }
                if (list.none { it.first == quality && it.second == url }) {
                    list.add(Pair(quality, url))
                }
            }
        }

        // New theme: file-dl gateway buttons, each page exposing HubCloud/GDFlix links
        val fileDlButtons = doc.select("a.file-dl-btn[href], a[href*=/file-dl/]")
            .mapNotNull { btn ->
                val href = btn.attr("abs:href").ifEmpty { btn.attr("href") }
                if (href.isBlank()) null else btn.text().trim() to href
            }
            .distinctBy { it.second }

        if (fileDlButtons.isNotEmpty()) {
            fileDlButtons.parallelCatchingFlatMap { (label, href) ->
                val quality = extractQuality(label)
                val page = client.newCall(GET(href, headers)).execute().use { it.asJsoup() }
                val scopes = if (isMovie) {
                    listOfNotNull(page.selectFirst(".server-buttons"))
                } else {
                    page.select(".ep-download-box").filter { box ->
                        Regex("""(?i)Episode\s*0*(\d+)""").find(box.text())?.groupValues?.get(1)?.toIntOrNull() == targetEp
                    }
                }
                scopes.flatMap { scope ->
                    scope.select("a[href]").mapNotNull { a ->
                        val url = a.attr("abs:href").ifEmpty { a.attr("href") }
                        val server = serverNameOf(a.text(), url) ?: return@mapNotNull null
                        Triple(quality, server, url)
                    }
                }
            }.forEach { (quality, server, url) -> addServerEntry(quality, server, url) }
        }

        val searchRecoverButtons = doc.select("a[href*=search-recover.php]")
            .mapNotNull { btn ->
                val href = btn.attr("abs:href").ifEmpty { btn.attr("href") }
                if (href.isBlank()) null else btn.text().trim() to href
            }
            .distinctBy { it.second }

        if (searchRecoverButtons.isNotEmpty()) {
            if (isMovie) {
                searchRecoverButtons.parallelCatchingFlatMap { (label, href) ->
                    val quality = extractQuality(label)
                    val hit = resolveSearchRecoverHits(href, allPages = false)
                        .firstOrNull { qualityMatches(it.name, quality) }
                    if (hit != null) listOf(Triple(quality, "HubCloud", hit.url)) else emptyList()
                }.forEach { (quality, server, url) -> addServerEntry(quality, server, url) }
            } else {
                searchRecoverButtons
                    .filter { it.first.contains("Single Epis", ignoreCase = true) }
                    .distinctBy { it.first.substringBefore("Single", "").trim().lowercase() + "|" + searchRecoverKey(it.second) }
                    .parallelCatchingFlatMap { (label, href) ->
                        val quality = extractQuality(label)
                        val hit = resolveSearchRecoverHits(href, allPages = true)
                            .firstOrNull { qualityMatches(it.name, quality) && hitMatchesEpisode(it.name, targetSeason, targetEp) }
                        if (hit != null) listOf(Triple(quality, "HubCloud", hit.url)) else emptyList()
                    }.forEach { (quality, server, url) -> addServerEntry(quality, server, url) }
            }
        }

        val mdriveButtons = doc.select("a[href*=mdrive.lol/archive/]")
            .mapNotNull { btn ->
                val href = btn.attr("abs:href").ifEmpty { btn.attr("href") }
                if (href.isBlank()) null else btn.text().trim() to href
            }
            .filter { it.first.contains("Single Epis", ignoreCase = true) }
            .distinctBy { it.second }

        if (!isMovie && mdriveButtons.isNotEmpty()) {
            mdriveButtons.parallelCatchingFlatMap { (_, href) ->
                val archive = client.newCall(GET(href, headers)).execute().use { it.asJsoup() }
                val archiveTitle = archive.selectFirst("h1.entry-title, h1")?.text() ?: archive.title()
                val archiveSeason = Regex("""(?i)Season\s*0*(\d+)""").find(archiveTitle)
                    ?.groupValues?.get(1)?.toIntOrNull() ?: targetSeason
                if (archiveSeason != targetSeason) return@parallelCatchingFlatMap emptyList()
                val head = archive.select("h5").firstOrNull { h ->
                    Regex("""(?i)^\s*EP\s*0*(\d+)""").find(h.text())?.groupValues?.get(1)?.toIntOrNull() == targetEp
                } ?: return@parallelCatchingFlatMap emptyList()
                val quality = extractQuality(head.text())
                val entries = mutableListOf<Triple<String, String, String>>()
                var sibling: Element? = head.nextElementSibling()
                while (true) {
                    val current = sibling ?: break
                    if (Regex("""(?i)^\s*EP\s*0*(\d+)""").containsMatchIn(current.text())) break
                    current.select("a[href]").forEach { anchor ->
                        val url = anchor.attr("abs:href").ifEmpty { anchor.attr("href") }
                        val server = serverNameOf(anchor.text(), url) ?: return@forEach
                        entries.add(Triple(quality, server, url))
                    }
                    sibling = current.nextElementSibling()
                }
                entries
            }.forEach { (quality, server, url) -> addServerEntry(quality, server, url) }
        }

        val qualityFiles = mutableListOf<Pair<String, String>>()

        if (isMovie) {
            // 1. Direct movie quality buttons
            doc.select("a[href*=/file/], div.movie-button-container a, a.movie-simple-button").forEach { btn ->
                val href = btn.attr("abs:href").ifEmpty { btn.attr("href") }
                if (href.isNotBlank() && qualityFiles.none { it.second == href }) {
                    val quality = Regex("""(?i)(480p|720p|1080p|4k|2160p)""").find(btn.text())?.groupValues?.get(1)?.uppercase() ?: "HD"
                    qualityFiles.add(Pair(quality, href))
                }
            }

            // 2. DooPlay Download Links Table (e.g. Inside Out 2)
            doc.select("#download .links_table tr, .links_table tr, tr[id^=link-]").forEach { tr ->
                val linkEl = tr.selectFirst("a[href*=/links/], td a[href*=/links/], td:first-child a") ?: return@forEach
                val linkHref = linkEl.attr("abs:href").ifEmpty { linkEl.attr("href") }
                if (linkHref.isBlank() || linkHref.contains("#") || linkHref.startsWith("javascript")) return@forEach

                val qText = tr.selectFirst("strong.quality, td:nth-child(2)")?.text() ?: ""
                val quality = Regex("""(?i)(480p|720p|1080p|4k|2160p)""").find(qText)?.groupValues?.get(1)?.uppercase()
                    ?: Regex("""(?i)(480p|720p|1080p|4k|2160p)""").find(linkEl.text())?.groupValues?.get(1)?.uppercase()
                    ?: "HD"

                val resolvedUrl = withContext(Dispatchers.IO) { resolveLinkRedirect(linkHref) }
                if (resolvedUrl.isNotBlank() && qualityFiles.none { it.second == resolvedUrl }) {
                    qualityFiles.add(Pair(quality, resolvedUrl))
                }
            }

            // 3. Single Movie LinkStore
            doc.select("a[href*=linkstore.zinkcloud.net], a[href*=linkstore.]").forEach { lsBtn ->
                val lsHref = lsBtn.attr("abs:href").ifEmpty { lsBtn.attr("href") }
                val lsText = lsBtn.text().trim()
                if (lsHref.isNotBlank() && !lsText.contains("Season", ignoreCase = true)) {
                    runCatching {
                        val lsDoc = withContext(Dispatchers.IO) {
                            client.newCall(GET(lsHref, headers)).execute().use { it.asJsoup() }
                        }
                        val pageTitle = lsDoc.title()
                        val quality = Regex("""(?i)(480p|720p|1080p|4k|2160p)""").find(pageTitle)?.groupValues?.get(1)?.uppercase() ?: "HD"
                        lsDoc.select("a[href*=/file/]").forEach { epLink ->
                            val fHref = epLink.attr("abs:href").ifEmpty { epLink.attr("href") }
                            if (fHref.isNotBlank() && qualityFiles.none { it.second == fHref }) {
                                qualityFiles.add(Pair(quality, fHref))
                            }
                        }
                    }
                }
            }
        } else {
            // TV series: find all linkstore batches for this season
            val linkStoreButtons = doc.select("a[href*=linkstore.zinkcloud.net], a[href*=linkstore.]")
            val seasonBatches = linkStoreButtons.filter { btn ->
                val sNum = Regex("""(?i)Season\s*0*(\d+)""").find(btn.text())?.groupValues?.get(1)?.toIntOrNull() ?: 1
                sNum == targetSeason
            }.ifEmpty { linkStoreButtons }

            seasonBatches.forEach { btn ->
                val href = btn.attr("href")
                val btnText = btn.text().trim()
                val quality = Regex("""(?i)(480p|720p|1080p|4k|2160p)""").find(btnText)?.groupValues?.get(1)?.uppercase() ?: "HD"

                runCatching {
                    val lsDoc = client.newCall(GET(href, headers)).execute().asJsoup()
                    lsDoc.select("a[href*=/file/]").forEach { epLink ->
                        val epText = epLink.text().trim()
                        if (epText.contains("Zip", ignoreCase = true)) return@forEach

                        val epNum = Regex("""(?i)EPISODE\s*-\s*0*(\d+)""").find(epText)?.groupValues?.get(1)?.toIntOrNull()
                            ?: Regex("""(?i)E0*(\d+)""").find(epText)?.groupValues?.get(1)?.toIntOrNull()

                        if (epNum == targetEp) {
                            val fileHref = epLink.attr("abs:href").ifEmpty { epLink.attr("href") }
                            if (fileHref.isNotBlank() && qualityFiles.none { it.second == fileHref }) {
                                qualityFiles.add(Pair(quality, fileHref))
                            }
                        }
                    }
                }
            }
        }

        qualityFiles.parallelCatchingFlatMap { (quality, fileUrl) ->
            resolveServersForFile(fileUrl).forEach { (serverName, url) -> addServerEntry(quality, serverName, url) }
            emptyList<Unit>()
        }

        return serverMap.map { (serverName, entries) ->
            Hoster(
                hosterName = serverName,
                hosterUrl = entries.joinToString(";;") { "${it.first}|${it.second}" },
            )
        }.sortedByDescending { it.hosterName.contains(prefServer, ignoreCase = true) }
    }

    private fun resolveLinkRedirect(linkUrl: String): String = try {
        val noRedirectClient = client.newBuilder().followRedirects(false).build()
        val resp = noRedirectClient.newCall(
            GET(linkUrl, headers.newBuilder().set("Referer", "$baseUrl/").build()),
        ).execute()
        val loc = resp.header("Location") ?: ""
        resp.close()
        loc.ifBlank {
            val resp2 = client.newCall(GET(linkUrl, headers.newBuilder().set("Referer", "$baseUrl/").build())).execute()
            val finalUrl = resp2.request.url.toString()
            resp2.close()
            finalUrl
        }
    } catch (e: Exception) {
        ""
    }

    private fun resolveServersForFile(fileUrl: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        if (fileUrl.isBlank()) return result

        try {
            // A. Handle GDFlix / Direct file pages
            if (fileUrl.contains("gdflix", ignoreCase = true) || fileUrl.contains("gdlink", ignoreCase = true)) {
                val gdResp = client.newCall(GET(fileUrl, headers.newBuilder().set("Referer", "$baseUrl/").build())).execute()
                val gdHtml = gdResp.body.string()
                gdResp.close()

                val gdDoc = Jsoup.parse(gdHtml, fileUrl)

                // 1. Instant DL [10GBPS]
                val instantHref = gdDoc.selectFirst("a[href*=instant.busycdn.xyz], a:contains(Instant DL)")?.let {
                    it.attr("abs:href").ifEmpty { it.attr("href") }
                } ?: ""
                if (instantHref.isNotBlank()) {
                    result["GDFlix"] = instantHref
                    result["Fast Cloud"] = instantHref
                }

                // 2. FAST CLOUD / ZIPDISK
                val cflareHref = gdDoc.selectFirst("a[href*=/cflare/]")?.let {
                    it.attr("abs:href").ifEmpty { it.attr("href") }
                } ?: ""
                if (cflareHref.isNotBlank()) {
                    result.putIfAbsent("Fast Cloud", cflareHref)
                }

                // 3. Direct server buttons
                gdDoc.select("a.btn[href], a[class*=btn][href]").forEach { a ->
                    val href = a.attr("abs:href").ifEmpty { a.attr("href") }
                    val label = a.text().lowercase()
                    if (href.isBlank() || href == fileUrl || href.startsWith("javascript")) return@forEach

                    when {
                        label.contains("hubcloud") || href.contains("hubcloud") -> result.putIfAbsent("HubCloud", href)
                        label.contains("filepress") || href.contains("filebee") -> result.putIfAbsent("FilePress", href)
                    }
                }
                return result
            }

            // B. Handle ZinkCloud (new4.zinkcloud.net/file/...)
            val fileId = fileUrl.substringAfterLast("/file/").substringBefore("?").substringBefore("/")
            if (fileId.isNotBlank()) {
                val hostUrl = fileUrl.toHttpUrlOrNull()
                val baseCloud = if (hostUrl != null) "${hostUrl.scheme}://${hostUrl.host}" else "https://new4.zinkcloud.net"

                // 1. Request masked route token
                val tokenUrl = "$baseCloud/ajax_generate_token.php?random_id=$fileId"
                val formBody = FormBody.Builder()
                    .add("random_id", fileId)
                    .build()

                val tokenReq = Request.Builder()
                    .url(tokenUrl)
                    .post(formBody)
                    .headers(headers.newBuilder().set("Referer", fileUrl).set("X-Requested-With", "XMLHttpRequest").build())
                    .build()

                val tokenResp = client.newCall(tokenReq).execute()
                val tokenJsonStr = tokenResp.body.string()
                tokenResp.close()

                val tokenJson = json.parseToJsonElement(tokenJsonStr).jsonObject
                val token = tokenJson["token"]?.jsonPrimitive?.content ?: ""
                if (token.isNotBlank()) {
                    // 2. Fetch DL Page
                    val dlUrl = "$baseCloud/dl/$token"
                    val dlResp = client.newCall(GET(dlUrl, headers.newBuilder().set("Referer", fileUrl).build())).execute()
                    val dlHtml = dlResp.body.string()
                    dlResp.close()

                    val dlDoc = Jsoup.parse(dlHtml, dlUrl)

                    // Extract Server Handler URL
                    val serverHandlerUrl = Regex("""const\s+SERVER_HANDLER_URL\s*=\s*["']([^"']+)["']""")
                        .find(dlHtml)?.groupValues?.get(1) ?: "https://new4.zinkcloud.net/server-handler.php"

                    // 3. Query server-handler
                    val targetServers = listOf(
                        Pair("worker", "Fast Cloud"),
                        Pair("hubcloud", "HubCloud"),
                        Pair("gdflix", "GDFlix"),
                        Pair("filepress", "FilePress"),
                    )

                    targetServers.forEach { (apiServerKey, displayServerName) ->
                        try {
                            val reqJson = """{"server":"$apiServerKey","random_id":"$fileId"}"""
                            val postReq = Request.Builder()
                                .url(serverHandlerUrl)
                                .post(reqJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
                                .headers(headers.newBuilder().set("Referer", dlUrl).set("X-Requested-With", "XMLHttpRequest").build())
                                .build()

                            val sResp = client.newCall(postReq).execute()
                            val sJsonStr = sResp.body.string()
                            sResp.close()

                            val sObj = json.parseToJsonElement(sJsonStr).jsonObject
                            val isSuccess = sObj["success"]?.jsonPrimitive?.booleanOrNull ?: false
                            val resUrl = sObj["url"]?.jsonPrimitive?.content ?: ""

                            if (isSuccess && resUrl.isNotBlank()) {
                                result[displayServerName] = resUrl
                            }
                        } catch (e: Exception) {
                            // skip server failure
                        }
                    }

                    // 4. Parse direct anchor links on DL page
                    dlDoc.select("a.btn[href], a[class*=btn][href]").forEach { a ->
                        val href = a.attr("abs:href").ifEmpty { a.attr("href") }
                        val label = a.text().lowercase()
                        if (href.isBlank() || href == dlUrl || href.startsWith("whatsapp") || href.startsWith("javascript")) return@forEach

                        when {
                            label.contains("hubcloud") || href.contains("hubcloud") -> {
                                result.putIfAbsent("HubCloud", href)
                            }

                            label.contains("gdflix") || href.contains("gdlink") -> {
                                result.putIfAbsent("GDFlix", href)
                            }

                            label.contains("filepress") || href.contains("filebee") -> {
                                result.putIfAbsent("FilePress", href)
                            }

                            label.contains("gcloud") || href.contains("gdshare") -> {
                                result.putIfAbsent("GCloud", href)
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            // ignore
        }

        return result
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val serverName = hoster.hosterName
        val qualityEntries = hoster.hosterUrl.split(";;").mapNotNull { item ->
            val parts = item.split("|")
            if (parts.size >= 2) Pair(parts[0], parts[1]) else null
        }

        val videoList = qualityEntries.parallelCatchingFlatMap { (quality, serverUrl) ->
            when {
                serverUrl.contains("instant.busycdn.xyz") || serverUrl.contains("busycdn") -> {
                    val redirectUrl = getRedirectUrl(serverUrl, "$baseUrl/")
                    val finalStreamUrl = if (redirectUrl.contains("?url=")) {
                        URLDecoder.decode(redirectUrl.substringAfter("?url="), "UTF-8")
                    } else {
                        redirectUrl
                    }
                    if (finalStreamUrl.isNotBlank()) {
                        listOf(
                            Video(
                                videoUrl = finalStreamUrl,
                                videoTitle = "$quality - $serverName",
                                headers = headers,
                                resolution = parseResolution(quality),
                            ),
                        )
                    } else {
                        emptyList()
                    }
                }

                serverName == "HubCloud" || serverUrl.contains("hubcloud") || serverUrl.contains("gamerxyt") -> {
                    resolveHubCloud(serverUrl, quality)
                }

                serverName == "GDFlix" || serverUrl.contains("gdflix") || serverUrl.contains("gdlink") || serverUrl.contains("only-apis") -> {
                    resolveGdflix(serverUrl, quality)
                }

                serverName == "Fast Cloud" -> {
                    val finalUrl = if (serverUrl.contains("/cflare/")) {
                        getRedirectUrl(serverUrl, "$baseUrl/")
                    } else {
                        serverUrl
                    }
                    listOf(
                        Video(
                            videoUrl = finalUrl,
                            videoTitle = "$quality - Fast Cloud",
                            headers = headers,
                            resolution = parseResolution(quality),
                        ),
                    )
                }

                else -> {
                    listOf(
                        Video(
                            videoUrl = serverUrl,
                            videoTitle = "$quality - $serverName",
                            headers = headers,
                            resolution = parseResolution(quality),
                        ),
                    )
                }
            }
        }

        return videoList.distinctBy { it.videoUrl }.sortVideos()
    }

    private fun resolveHubCloud(hubCloudUrl: String, baseQuality: String): List<Video> {
        val list = mutableListOf<Video>()
        try {
            val resp = client.newCall(GET(hubCloudUrl, headers)).execute()
            val html = resp.body.string()
            resp.close()

            val doc = Jsoup.parse(html, hubCloudUrl)
            val downloadHref = doc.selectFirst("a[href*=gamerxyt.com/hubcloud.php], a#download")?.attr("abs:href")
                ?: doc.selectFirst("a#download")?.attr("href")
                ?: ""

            if (downloadHref.isNotBlank()) {
                val resp2 = client.newCall(GET(downloadHref, headers.newBuilder().set("Referer", hubCloudUrl).build())).execute()
                val doc2 = resp2.asJsoup()
                resp2.close()

                val cardHeaderQuality = doc2.selectFirst("div.card-header")?.text()?.let { text ->
                    Regex("""(?i)(480p|720p|1080p|4k|2160p)""").find(text)?.groupValues?.get(1)?.uppercase()
                }
                val qualityLabel = cardHeaderQuality ?: baseQuality

                var tboxHref: String? = null
                var tboxQuality: String? = null
                doc2.select("a.btn, a[class*=btn]").forEach { btn ->
                    val href = btn.attr("abs:href").ifEmpty { btn.attr("href") }
                    val label = btn.text().lowercase()

                    when {
                        label.contains("fsl") || label.contains("download file") -> {
                            val directLink = if (href.contains("r2.cloudflarestorage.com")) href else getRedirectUrl(href, downloadHref)
                            if (directLink.isNotBlank() && isStreamReachable(directLink, downloadHref)) {
                                list.add(
                                    Video(
                                        videoUrl = directLink,
                                        videoTitle = "$qualityLabel - HubCloud [FSL]",
                                        headers = headers,
                                        resolution = parseResolution(qualityLabel),
                                    ),
                                )
                            }
                        }

                        label.contains("10gbps") || label.contains("10 gbps") -> {
                            try {
                                val gpdlResp = client.newCall(GET(href, headers)).execute()
                                val finalUrl = gpdlResp.request.url.toString()
                                gpdlResp.close()

                                if (finalUrl.contains("gamerxyt.com/dl.php?link=")) {
                                    val direct = URLDecoder.decode(finalUrl.substringAfter("dl.php?link="), "UTF-8")
                                    if (direct.isNotBlank()) {
                                        list.add(
                                            Video(
                                                videoUrl = direct,
                                                videoTitle = "$qualityLabel - HubCloud [10Gbps]",
                                                headers = headers,
                                                resolution = parseResolution(qualityLabel),
                                            ),
                                        )
                                    }
                                } else if (finalUrl.contains("googleusercontent.com")) {
                                    list.add(
                                        Video(
                                            videoUrl = finalUrl,
                                            videoTitle = "$qualityLabel - HubCloud [10Gbps]",
                                            headers = headers,
                                            resolution = parseResolution(qualityLabel),
                                        ),
                                    )
                                }
                            } catch (e: Exception) {
                                // ignore
                            }
                        }

                        label.contains("gofile") -> {
                            list.addAll(resolveGofile(href, qualityLabel))
                        }

                        label.contains("tbox") -> {
                            if (tboxHref == null) {
                                tboxHref = href
                                tboxQuality = qualityLabel
                            }
                        }

                        label.contains("pixeldrain") || label.contains("pixel") -> {
                            val pxlMatch = Regex("""var\s+pxl\s*=\s*"([^"]+)"""").find(doc2.html())
                            val realLink = pxlMatch?.groupValues?.get(1) ?: href
                            val fileId = realLink.substringAfterLast("/u/").substringAfterLast("/file/").substringBefore("?")
                            if (fileId.isNotBlank()) {
                                val pixeldrainUrl = "https://pixeldrain.com/api/file/$fileId?download"
                                if (isStreamReachable(pixeldrainUrl, downloadHref)) {
                                    list.add(
                                        Video(
                                            videoUrl = pixeldrainUrl,
                                            videoTitle = "$qualityLabel - HubCloud [Pixeldrain]",
                                            headers = headers,
                                            resolution = parseResolution(qualityLabel),
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }

                if (list.isEmpty() && tboxHref != null) {
                    val quality = tboxQuality ?: qualityLabel
                    val zipUrl = resolveTboxZip(tboxHref!!, downloadHref)
                    if (zipUrl.isNotBlank()) {
                        list.add(
                            Video(
                                videoUrl = "https://${TboxStreamInterceptor.HOST}${TboxStreamInterceptor.PATH}?url=${URLEncoder.encode(zipUrl, "UTF-8")}",
                                videoTitle = "$quality - HubCloud [TBOX]",
                                headers = headers,
                                resolution = parseResolution(quality),
                            ),
                        )
                    }
                }
            }
        } catch (e: Exception) {
            // ignore
        }
        return list
    }

    private fun resolveSearchRecoverHits(searchUrl: String, allPages: Boolean): List<SearchHit> {
        val httpUrl = searchUrl.toHttpUrlOrNull() ?: return emptyList()
        val rawQuery = httpUrl.queryParameter("q").orEmpty()
        if (rawQuery.isBlank()) return emptyList()
        val decoded = try {
            String(Base64.decode(rawQuery, Base64.DEFAULT), Charsets.UTF_8)
        } catch (e: Exception) {
            rawQuery
        }
        val query = decoded.replace(Regex("""(?i)^\s*Download\s+"""), "").trim()
        val apiUrl = httpUrl.newBuilder()
            .setQueryParameter("api", "search")
            .setQueryParameter("q", query)
            .setQueryParameter("page", "1")
            .build()
        val hits = mutableListOf<SearchHit>()
        var page = 1
        while (page <= 10) {
            val pageUrl = apiUrl.newBuilder().setQueryParameter("page", page.toString()).build()
            val body = try {
                val request = Request.Builder()
                    .url(pageUrl)
                    .headers(
                        headers.newBuilder()
                            .set("Accept", "application/json")
                            .set("Referer", searchUrl)
                            .build(),
                    )
                    .build()
                client.newCall(request).execute().use { response ->
                    if (response.code !in 200..299) "" else response.body.string()
                }
            } catch (e: Exception) {
                return hits
            }
            if (body.isBlank()) return hits
            val root = try {
                json.parseToJsonElement(body).jsonObject
            } catch (e: Exception) {
                return hits
            }
            val pageHits = root["hits"]?.jsonArray ?: return hits
            pageHits.forEach { hit ->
                val obj = hit.jsonObject
                val url = obj["url"]?.jsonPrimitive?.content.orEmpty()
                if (url.isNotBlank()) {
                    hits.add(SearchHit(obj["file_name"]?.jsonPrimitive?.content.orEmpty(), url))
                }
            }
            if (!allPages) return hits
            val found = root["found"]?.jsonPrimitive?.content?.toIntOrNull() ?: hits.size
            if (pageHits.isEmpty() || hits.size >= found || page >= 10) return hits
            page++
        }
        return hits
    }

    private fun parseSearchRecoverEpisodes(
        hits: List<SearchHit>,
        fallbackSeason: Int,
        allowedSeasons: Set<Int>?,
        anime: SAnime,
    ): List<SEpisode> {
        val pairs = mutableSetOf<Pair<Int, Int>>()
        for (hit in hits) {
            if (hit.name.endsWith(".zip", ignoreCase = true)) continue
            val se = Regex("""(?i)S0*(\d+)\s*E0*(\d+)""").find(hit.name)
            if (se != null) {
                val season = se.groupValues[1].toInt()
                if (allowedSeasons == null || season in allowedSeasons) {
                    pairs.add(season to se.groupValues[2].toInt())
                }
                continue
            }
            val ep = Regex("""(?i)Episode\s*0*(\d+)""").find(hit.name)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""(?i)\bE0*(\d+)\b""").find(hit.name)?.groupValues?.get(1)?.toIntOrNull()
                ?: continue
            if (allowedSeasons == null || fallbackSeason in allowedSeasons) {
                pairs.add(fallbackSeason to ep)
            }
        }
        return episodesFromPairs(pairs, anime)
    }

    private fun episodesFromPairs(pairs: Collection<Pair<Int, Int>>, anime: SAnime): List<SEpisode> {
        val sorted = pairs.sortedWith(compareBy<Pair<Int, Int>> { it.first }.thenBy { it.second })
        val multiSeason = sorted.map { it.first }.distinct().size > 1
        return sorted.map { (season, ep) ->
            SEpisode.create().apply {
                name = if (multiSeason) "Season $season - Episode $ep" else "Episode $ep"
                setUrlWithoutDomain("${anime.url}#season=$season&ep=$ep")
                episode_number = if (multiSeason) (season * 100 + ep).toFloat() else ep.toFloat()
            }
        }
    }

    private fun qualityMatches(name: String, quality: String): Boolean =
        name.contains(quality, ignoreCase = true) ||
            (quality == "4K" && name.contains("2160p", ignoreCase = true)) ||
            (quality == "2160P" && name.contains("4k", ignoreCase = true))

    private fun hitMatchesEpisode(name: String, season: Int, ep: Int): Boolean {
        val se = Regex("""(?i)S0*(\d+)\s*E0*(\d+)""").find(name)
        if (se != null) {
            return se.groupValues[1].toInt() == season && se.groupValues[2].toInt() == ep
        }
        val e = Regex("""(?i)\bE0*(\d+)\b""").find(name) ?: return false
        return e.groupValues[1].toInt() == ep
    }

    private fun seasonRangeFromTitle(title: String): Set<Int>? {
        val range = Regex("""(?i)Season\s*0*(\d+)\s*[-–—]\s*(?:Season\s*)?0*(\d+)""").find(title)
        if (range != null) {
            val first = range.groupValues[1].toInt()
            val last = range.groupValues[2].toInt()
            if (first <= last) return (first..last).toSet()
        }
        val single = Regex("""(?i)Season\s*0*(\d+)""").find(title)
        if (single != null) return setOf(single.groupValues[1].toInt())
        return null
    }

    private fun searchRecoverKey(searchUrl: String): String {
        val httpUrl = searchUrl.toHttpUrlOrNull() ?: return searchUrl
        val raw = httpUrl.queryParameter("q").orEmpty()
        val decoded = try {
            String(Base64.decode(raw, Base64.DEFAULT), Charsets.UTF_8)
        } catch (e: Exception) {
            raw
        }
        return httpUrl.host + "|" + decoded.replace(Regex("""(?i)^\s*Download\s+"""), "").trim().lowercase()
    }

    private fun resolveTboxZip(tboxUrl: String, referer: String): String {
        if (tboxUrl.contains("workers.dev")) return tboxUrl
        try {
            var deadline = System.currentTimeMillis() + 30_000L
            var etaSeen = false
            while (System.currentTimeMillis() < deadline) {
                val response = client.newCall(GET(tboxUrl, headers.newBuilder().set("Referer", referer).build())).execute()
                val html = response.body.string()
                response.close()
                val link = Regex(""""state":"ready","link":"([^"]+)"""")
                    .find(html)?.groupValues?.get(1)
                if (link != null) {
                    return link.replace("\\/", "/").replace("\\u0026", "&")
                }
                val state = Regex(""""state":"([^"]+)"""").find(html)?.groupValues?.get(1).orEmpty()
                if (state.contains("fail", ignoreCase = true) || state.contains("error", ignoreCase = true)) {
                    return ""
                }
                if (!etaSeen) {
                    val eta = Regex(""""eta":(\d+)""").find(html)?.groupValues?.get(1)?.toLongOrNull() ?: 30L
                    val waitSeconds = maxOf(30L, minOf(eta + 20L, 90L))
                    deadline = System.currentTimeMillis() + waitSeconds * 1000L
                    etaSeen = true
                }
                Thread.sleep(1500)
            }
            return ""
        } catch (e: Exception) {
            return ""
        }
    }

    private fun resolveGofile(gofileUrl: String, baseQuality: String): List<Video> {
        val code = gofileUrl.substringAfter("/d/", "").substringBefore("/").substringBefore("?").substringBefore("#")
        if (code.isBlank()) return emptyList()
        if (System.currentTimeMillis() - gofileContentsBlockedAt < 120_000L) return emptyList()
        val token = gofileToken() ?: return emptyList()
        val contentUrl = "https://api.gofile.io/contents/$code?contentFilter=&page=1&pageSize=1000&sortField=name&sortDirection=1"
        val reqHeaders = Headers.Builder()
            .add("User-Agent", GOFILE_UA)
            .add("Accept", "application/json, text/plain, */*")
            .add("Authorization", "Bearer $token")
            .add("X-Website-Token", gofileWebsiteToken(token))
            .add("X-BL", GOFILE_LANG)
            .add("Referer", "https://gofile.io/")
            .add("Origin", "https://gofile.io")
            .build()

        val (statusCode, body) = try {
            client.newCall(GET(contentUrl, reqHeaders)).execute().use { it.code to it.body.string() }
        } catch (e: Exception) {
            gofileContentsBlockedAt = System.currentTimeMillis()
            return emptyList()
        }
        if (statusCode !in 200..299) {
            if (statusCode == 429) gofileContentsBlockedAt = System.currentTimeMillis()
            if (statusCode == 401) gofileGuestToken = null
            return emptyList()
        }

        val root = try {
            json.parseToJsonElement(body).jsonObject
        } catch (e: Exception) {
            return emptyList()
        }
        val status = root["status"]?.jsonPrimitive?.content
        if (status != "ok") {
            if (status == "error-rateLimit") gofileContentsBlockedAt = System.currentTimeMillis()
            if (status?.contains("token", ignoreCase = true) == true) gofileGuestToken = null
            return emptyList()
        }

        val data = root["data"]?.jsonObject ?: return emptyList()
        val links = mutableListOf<String>()
        val children = data["children"]?.jsonObject
        if (children != null) {
            children.values.forEach { child ->
                val childObj = child.jsonObject
                if (childObj["type"]?.jsonPrimitive?.content == "file") {
                    childObj["link"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }?.let { links.add(it) }
                }
            }
        } else {
            data["link"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }?.let { links.add(it) }
        }

        return links.mapNotNull { link ->
            if (!isStreamReachable(link, "https://gofile.io/", cookie = "accountToken=$token")) return@mapNotNull null
            Video(
                videoUrl = link,
                videoTitle = "$baseQuality - HubCloud [Gofile]",
                headers = headers.newBuilder()
                    .set("Referer", "https://gofile.io/")
                    .set("User-Agent", GOFILE_UA)
                    .set("Cookie", "accountToken=$token")
                    .build(),
                resolution = parseResolution(baseQuality),
            )
        }
    }

    private fun gofileToken(): String? {
        gofileGuestToken?.let { return it }
        if (System.currentTimeMillis() - gofileTokenFailedAt < 30_000L) return null
        return synchronized(gofileTokenLock) {
            gofileGuestToken
                ?: createGofileAccount()?.also { gofileGuestToken = it }
                ?: run {
                    gofileTokenFailedAt = System.currentTimeMillis()
                    null
                }
        }
    }

    private fun createGofileAccount(): String? = try {
        val request = Request.Builder()
            .url("https://api.gofile.io/accounts")
            .post("{}".toRequestBody("application/json".toMediaType()))
            .header("User-Agent", GOFILE_UA)
            .header("Accept", "application/json, text/plain, */*")
            .header("Referer", "https://gofile.io/")
            .header("Origin", "https://gofile.io")
            .build()
        client.newCall(request).execute().use { response ->
            if (response.code !in 200..299) {
                null
            } else {
                json.parseToJsonElement(response.body.string()).jsonObject["data"]
                    ?.jsonObject?.get("token")?.jsonPrimitive?.content
            }
        }
    } catch (e: Exception) {
        null
    }

    private fun gofileWebsiteToken(token: String): String {
        val bucket = System.currentTimeMillis() / 1000L / 14400L
        val payload = "$GOFILE_UA::$GOFILE_LANG::$token::$bucket::$GOFILE_SALT"
        val digest = MessageDigest.getInstance("SHA-256").digest(payload.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    private fun isStreamReachable(url: String, referer: String, cookie: String? = null): Boolean = try {
        val headerBuilder = headers.newBuilder()
            .set("Referer", referer)
            .set("User-Agent", GOFILE_UA)
        if (cookie != null) headerBuilder.set("Cookie", cookie)
        val request = GET(url, headerBuilder.build()).newBuilder().header("Range", "bytes=0-1023").build()
        client.newCall(request).execute().use { response ->
            val contentType = response.header("Content-Type").orEmpty().lowercase()
            response.code in 200..299 && !contentType.startsWith("text/html")
        }
    } catch (e: Exception) {
        false
    }

    private fun resolveGdflix(gdflixUrl: String, baseQuality: String): List<Video> {
        val list = mutableListOf<Video>()
        try {
            val resp = client.newCall(GET(gdflixUrl, headers)).execute()
            val finalUrl = resp.request.url.toString()
            val html = resp.body.string()
            resp.close()

            val doc = Jsoup.parse(html, finalUrl)
            val cflareHref = doc.selectFirst("a[href*=/cflare/]")?.attr("abs:href").orEmpty()
            if (cflareHref.isNotBlank()) {
                val cfResp = client.newCall(GET(cflareHref, headers.newBuilder().set("Referer", finalUrl).build())).execute()
                val cfUrl = cfResp.request.url.toString()
                val cfHtml = cfResp.body.string()
                cfResp.close()

                val cfDoc = Jsoup.parse(cfHtml, cfUrl)
                val directLink = cfDoc.selectFirst(
                    "a:contains(Cloud Resume Download), a[href*=cloud-dl], a[href*=.workers.dev]",
                )?.attr("abs:href").orEmpty()

                if (directLink.isNotBlank()) {
                    list.add(
                        Video(
                            videoUrl = directLink,
                            videoTitle = "$baseQuality - GDFlix (ZIP)",
                            headers = headers,
                            resolution = parseResolution(baseQuality),
                        ),
                    )
                }
            }
        } catch (e: Exception) {
            // ignore
        }
        return list
    }

    private fun getRedirectUrl(url: String, referer: String): String = try {
        val noRedirectClient = client.newBuilder().followRedirects(false).build()
        val req = Request.Builder()
            .url(url)
            .head()
            .headers(headers.newBuilder().set("Referer", referer).build())
            .build()
        val resp = noRedirectClient.newCall(req).execute()
        val loc = resp.header("Location") ?: ""
        resp.close()
        if (loc.isNotBlank()) {
            loc
        } else {
            val fullResp = client.newCall(GET(url, headers.newBuilder().set("Referer", referer).build())).execute()
            val finalUrl = fullResp.request.url.toString()
            fullResp.close()
            finalUrl
        }
    } catch (e: Exception) {
        url
    }

    private fun parseResolution(quality: String): Int = when {
        quality.contains("2160", ignoreCase = true) || quality.contains("4k", ignoreCase = true) -> 2160
        quality.contains("1080", ignoreCase = true) -> 1080
        quality.contains("720", ignoreCase = true) -> 720
        quality.contains("480", ignoreCase = true) -> 480
        quality.contains("360", ignoreCase = true) -> 360
        else -> 0
    }

    private fun extractQuality(text: String): String = Regex("""(?i)(2160p|4k|1080p|720p|480p|360p)""").find(text)?.groupValues?.get(1)?.uppercase() ?: "HD"

    private fun serverNameOf(text: String, url: String): String? {
        val lowerText = text.lowercase()
        val lowerUrl = url.lowercase()
        return when {
            lowerText.contains("hubcloud") || lowerUrl.contains("hubcloud") || lowerUrl.contains("gamerxyt") -> "HubCloud"

            lowerText.contains("gdflix") ||
                lowerUrl.contains("gdflix") ||
                lowerUrl.contains("only-apis") ||
                lowerUrl.contains("gdlink") -> "GDFlix"

            else -> null
        }
    }

    // ============================ Preferences & Sorting ===================
    override fun List<Video>.sortVideos(): List<Video> {
        val prefQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT

        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(prefQuality, ignoreCase = true) }
                .thenByDescending { it.resolution ?: 0 },
        )
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred Server",
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
            entries = listOf("HubCloud", "GDFlix", "Fast Cloud", "FilePress"),
            entryValues = listOf("HubCloud", "GDFlix", "Fast Cloud", "FilePress"),
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred Quality",
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
            entries = listOf("1080p", "720p", "480p"),
            entryValues = listOf("1080", "720", "480"),
        )
        screen.addSetPreference(
            key = PREF_EXCLUDE_SERVERS_KEY,
            title = "Exclude Servers",
            summary = "Select server folders to hide",
            entries = listOf("HubCloud", "GDFlix", "Fast Cloud", "FilePress"),
            entryValues = listOf("HubCloud", "GDFlix", "Fast Cloud", "FilePress"),
            default = emptySet(),
        )
    }

    companion object {
        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "HubCloud"
        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private const val PREF_EXCLUDE_SERVERS_KEY = "pref_exclude_servers"
        private const val GOFILE_UA = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Mobile Safari/537.36"
        private const val GOFILE_LANG = "en-US"
        private const val GOFILE_SALT = "12af056dacea0b"
        private val DATE_FORMAT = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    }
}
