package eu.kanade.tachiyomi.animeextension.en.anikura

import androidx.preference.PreferenceScreen
import aniyomi.lib.m3u8server.M3u8Integration
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import extensions.utils.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.model.VideoThumbnails
import extensions.utils.UrlUtils
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Document
import org.jsoup.parser.Parser
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Anikura :
    AniSource(),
    ConfigurableAnimeSource {

    private val preferences by getPreferencesLazy()

    private val isTrialExpired: Boolean
        get() = System.currentTimeMillis() >= TRIAL_EXPIRATION_TIMESTAMP

    override val baseUrl: String
        get() = if (isTrialExpired) EXPIRED_BASE_URL else MAIN_BASE_URL

    override val supportsLatest = true
    override val hasRelatedAnime = true

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 4, period = 1.seconds)

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$MAIN_BASE_URL/")
        .add("Accept-Language", "en-US,en;q=0.9")

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val m3u8Integration by lazy { M3u8Integration(client) }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        if (isTrialExpired) return@withContext getTrialExpiredPage()

        val doc = client.get("$baseUrl/browse?sort=popular&page=$page", headers).use { it.asJsoup() }
        parseAnimeListPage(doc, page)
    }

    // ============================== Latest ================================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        if (isTrialExpired) return@withContext getTrialExpiredPage()

        val doc = client.get("$baseUrl/browse?sort=trending&page=$page", headers).use { it.asJsoup() }
        parseAnimeListPage(doc, page)
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        if (isTrialExpired) return@withContext getTrialExpiredPage()

        if (query.isNotBlank()) {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            val doc = client.get("$baseUrl/search?q=$encodedQuery", headers).use { it.asJsoup() }
            return@withContext parseAnimeListPage(doc, page)
        }

        val urlBuilder = "$baseUrl/browse".toHttpUrl().newBuilder().apply {
            addQueryParameter("page", page.toString())
        }

        filters.forEach { filter ->
            when (filter) {
                is Filters.SortFilter -> if (!filter.isDefault()) urlBuilder.addQueryParameter("sort", filter.toUriPart())

                is Filters.StatusFilter -> if (!filter.isDefault()) urlBuilder.addQueryParameter("status", filter.toUriPart())

                is Filters.FormatFilter -> if (!filter.isDefault()) urlBuilder.addQueryParameter("format", filter.toUriPart())

                is Filters.AudioFilter -> if (!filter.isDefault()) urlBuilder.addQueryParameter("audio", filter.toUriPart())

                is Filters.YearFilter -> if (filter.state.isNotBlank()) urlBuilder.addQueryParameter("year", filter.state.trim())

                is Filters.GenreFilter -> {
                    val included = filter.getIncluded()
                    if (included.isNotEmpty()) {
                        urlBuilder.addQueryParameter("genre", included.joinToString(","))
                    }
                }

                else -> {}
            }
        }

        val doc = client.get(urlBuilder.build().toString(), headers).use { it.asJsoup() }
        parseAnimeListPage(doc, page)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Text search ignores filter selections"),
        Filters.SortFilter(),
        Filters.StatusFilter(),
        Filters.FormatFilter(),
        Filters.AudioFilter(),
        Filters.YearFilter(),
        Filters.GenreFilter(Filters.GENRES),
    )

    private fun parseAnimeListPage(doc: Document, page: Int): AnimesPage {
        val seen = mutableSetOf<String>()
        val animeList = mutableListOf<SAnime>()

        doc.select("a[href*='/anime/']").forEach { element ->
            val href = element.attr("href")
            if (!href.contains(Regex("""/anime/\d+/"""))) return@forEach
            val cleanHref = href.substringBefore("?")
            if (!seen.add(cleanHref)) return@forEach

            val title = element.selectFirst("h1, h2, h3, h4, .poster-title, .film-name")?.text()?.trim()
                ?: element.selectFirst("img")?.attr("alt")?.trim()
                ?: ""
            if (title.isBlank()) return@forEach

            val rawImg = element.selectFirst("img")?.let {
                it.attr("src").ifBlank { it.attr("data-src") }
            }
            val thumbnail = extractImageUrl(rawImg)

            animeList.add(
                SAnime.create().apply {
                    this.title = title
                    this.thumbnail_url = thumbnail
                    this.setUrlWithoutDomain(cleanHref)
                    this.fetch_type = FetchType.Episodes
                },
            )
        }

        val hasNextPage = doc.selectFirst("a[href*='page=${page + 1}']") != null || animeList.size >= 30
        return AnimesPage(animeList, hasNextPage)
    }

    private fun getTrialExpiredPage(): AnimesPage {
        val expiredAnime = SAnime.create().apply {
            title = "Trial Period Expired (5 Days Over)"
            thumbnail_url = EXPIRED_BASE_URL
            url = "#trial-expired"
            fetch_type = FetchType.Episodes
        }
        return AnimesPage(listOf(expiredAnime), false)
    }

    // ===================== Anime Details & Episodes =======================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = withContext(Dispatchers.IO) {
        if (isTrialExpired || anime.url == "#trial-expired") {
            val expiredAnime = if (fetchDetails) {
                SAnime.create().apply {
                    url = anime.url
                    title = "Trial Period Expired"
                    thumbnail_url = EXPIRED_BASE_URL
                    description = "The 5-day trial period has ended. The base URL is now set to $EXPIRED_BASE_URL"
                    status = SAnime.COMPLETED
                }
            } else {
                null
            }
            val expiredEpisodes = if (fetchEpisodes) emptyList<SEpisode>() else null
            return@withContext SAnimeUpdate(expiredAnime ?: anime, expiredEpisodes ?: episodes)
        }

        val html = client.get("$baseUrl${anime.url}", headers).use { it.body.string() }

        val updatedAnime = if (fetchDetails) {
            val doc = org.jsoup.Jsoup.parse(html)

            val title = Regex("""<meta[^>]+property="og:title"[^>]+content="([^"]+)"""").find(html)?.groupValues?.get(1)
                ?.let { Parser.unescapeEntities(it, false) }
                ?: doc.selectFirst("h1 span.sr-only, h1")?.text()?.trim()
                ?: anime.title

            val poster = Regex("""\\\"poster\\\":\\\"([^\\\"]+)\\\"""").find(html)?.groupValues?.get(1)
                ?: extractImageUrl(doc.selectFirst("img.poster-image, div.poster-frame img")?.attr("src"))
                ?: anime.thumbnail_url

            val statusRaw = Regex("""\\\"status\\\":\\\"([^\\\"]+)\\\"""").find(html)?.groupValues?.get(1)
                ?: doc.selectFirst("span.status")?.text()?.trim()

            val genresRaw = Regex("""\\\"genres\\\":\[([^\]]+)\]""").find(html)?.groupValues?.get(1)
                ?.replace(Regex("""[\\"]"""), "")

            val studiosRaw = Regex("""\\\"studios\\\":\[([^\]]+)\]""").find(html)?.groupValues?.get(1)
                ?.replace(Regex("""[\\"]"""), "")

            val score = Regex("""\\\"score\\\":\\\"([^\\\"]+)\\\"""").find(html)?.groupValues?.get(1)?.toDoubleOrNull()

            val descriptionRaw = extractDescription(html, doc)

            SAnime.create().apply {
                url = anime.url
                this.title = title
                this.thumbnail_url = poster
                this.genre = genresRaw?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() }?.joinToString(", ")
                this.author = studiosRaw?.split(",")?.map { it.trim() }?.filter { it.isNotBlank() }?.joinToString(", ")
                this.status = when {
                    statusRaw == null -> SAnime.UNKNOWN
                    statusRaw.contains("Ongoing", ignoreCase = true) || statusRaw.contains("Airing", ignoreCase = true) || statusRaw.contains("RELEASING", ignoreCase = true) -> SAnime.ONGOING
                    statusRaw.contains("Finished", ignoreCase = true) || statusRaw.contains("COMPLETED", ignoreCase = true) -> SAnime.COMPLETED
                    else -> SAnime.UNKNOWN
                }
                this.description = buildString {
                    if (score != null && score > 0.0) {
                        append("★ %.1f / 10\n\n".format(Locale.US, score))
                    }
                    if (!descriptionRaw.isNullOrBlank()) {
                        append(descriptionRaw)
                    }
                }.trim()
            }
        } else {
            null
        }

        val updatedEpisodes = if (fetchEpisodes) {
            parseEpisodeList(html, anime)
        } else {
            null
        }

        SAnimeUpdate(updatedAnime ?: anime, updatedEpisodes ?: episodes)
    }

    // =========================== Related Anime ============================
    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> = withContext(Dispatchers.IO) {
        if (isTrialExpired || anime.url == "#trial-expired") return@withContext emptyList()

        val (html, currentPath) = client.get("$baseUrl${anime.url}", headers).use { response ->
            response.body.string() to response.request.url.encodedPath
        }
        val seen = mutableSetOf(currentPath)
        val related = mutableListOf<SAnime>()

        // 1. Seasons / sequels / prequels in RSC payload
        extractEscapedJsonArray(html, """\"seasons\":""")?.let { seasons ->
            for (i in 0 until seasons.length()) {
                val item = seasons.optJSONObject(i) ?: continue
                if (item.optBoolean("isCurrent", false)) continue
                if (item.optString("relationType").equals("ARC", ignoreCase = true)) continue

                val match = item.optJSONObject("match") ?: continue
                val id = match.optInt("id", 0)
                val slug = match.optString("slug")
                if (id <= 0 || slug.isBlank()) continue

                val href = "/anime/$id/$slug"
                if (!seen.add(href)) continue

                val title = match.optString("title").ifBlank { item.optString("cardTitle") }
                if (title.isBlank()) continue

                val rawPoster = match.optString("poster").ifBlank {
                    item.optJSONObject("media")?.optJSONObject("coverImage")?.optString("large").orEmpty()
                }

                related.add(
                    SAnime.create().apply {
                        this.title = title
                        this.thumbnail_url = extractImageUrl(rawPoster)
                        this.setUrlWithoutDomain(href)
                        this.fetch_type = FetchType.Episodes
                    },
                )
            }
        }

        // 2. "Related" panel items in RSC payload
        val relPanelIdx = html.indexOf("""\"Related\",\"panel\":""")
        if (relPanelIdx != -1) {
            extractEscapedJsonArray(html, """\"items\":""", relPanelIdx)?.let { items ->
                for (i in 0 until items.length()) {
                    val item = items.optJSONObject(i) ?: continue
                    val href = item.optString("href").substringBefore("?").substringBefore("#")
                    if (!href.contains(Regex("""^/anime/\d+/""")) || !seen.add(href)) continue

                    val match = item.optJSONObject("match")
                    val title = item.optString("cardTitle").ifBlank { match?.optString("title").orEmpty() }
                    if (title.isBlank()) continue

                    val rawPoster = match?.optString("poster")?.ifBlank { null }
                        ?: item.optJSONObject("media")?.optJSONObject("coverImage")?.optString("large")

                    related.add(
                        SAnime.create().apply {
                            this.title = title
                            this.thumbnail_url = extractImageUrl(rawPoster)
                            this.setUrlWithoutDomain(href)
                            this.fetch_type = FetchType.Episodes
                        },
                    )
                }
            }
        }

        if (related.isEmpty()) emptyList() else listOf(Related("Related", related))
    }

    private fun extractEscapedJsonArray(html: String, keyMarker: String, fromIndex: Int = 0): JSONArray? {
        val idx = html.indexOf(keyMarker, fromIndex)
        if (idx == -1) return null
        val start = html.indexOf('[', idx + keyMarker.length)
        if (start == -1) return null

        var depth = 0
        var inStr = false
        var escape = false
        var i = start
        while (i < html.length) {
            val ch = html[i]
            if (escape) {
                escape = false
            } else if (ch == '\\') {
                if (i + 1 < html.length && html[i + 1] == '"') {
                    inStr = !inStr
                    i += 2
                    continue
                }
                escape = true
            } else if (!inStr) {
                if (ch == '[') {
                    depth++
                } else if (ch == ']') {
                    depth--
                    if (depth == 0) {
                        val unescaped = html.substring(start, i + 1)
                            .replace("""\"""", "\"")
                            .replace("""\\""", "\\")
                        return runCatching { JSONArray(unescaped) }.getOrNull()
                    }
                }
            }
            i++
        }
        return null
    }

    // ============================== Episodes ==============================
    private fun parseEpisodeList(html: String, anime: SAnime): List<SEpisode> {
        val matches = Regex("""\\\"id\\\":(\d+),\\\"number\\\":(\d+),\\\"title\\\":\\\"([^\\\"]*)\\\"""").findAll(html)
        val epTitles = mutableMapOf<Int, String>()

        matches.forEach { m ->
            val num = m.groupValues[2].toIntOrNull() ?: return@forEach
            val title = m.groupValues[3].trim()
            val existing = epTitles[num]
            if (existing == null || (existing.startsWith("Episode ", ignoreCase = true) && !title.startsWith("Episode ", ignoreCase = true))) {
                epTitles[num] = title
            }
        }

        if (epTitles.isEmpty()) {
            val epCount = Regex("""\\\"episodeCount\\\":(\d+)""").find(html)?.groupValues?.get(1)?.toIntOrNull()
                ?: Regex("""\\\"episodes\\\":\\\"(\d+)\\\"""").find(html)?.groupValues?.get(1)?.toIntOrNull()
                ?: 1
            for (i in 1..epCount) {
                epTitles[i] = "Episode $i"
            }
        }

        val showThumbnails = preferences.getBoolean(PREF_SHOW_THUMBNAILS_KEY, PREF_SHOW_THUMBNAILS_DEFAULT)

        // Extract episode thumbnails / stills
        val epThumbnails = mutableMapOf<Int, String>()
        val stillMatches = Regex("""/api/episode-(?:still|thumbs)/[0-9]+/(\d+)\?src=([^\s"'\\<>&]+)""").findAll(html)
        for (m in stillMatches) {
            val num = m.groupValues[1].toIntOrNull() ?: continue
            val rawSrc = m.groupValues[2]
            val decodedUrl = try {
                val decoded = URLDecoder.decode(rawSrc, "UTF-8")
                if (decoded.startsWith("http")) decoded else UrlUtils.fixUrl(decoded, MAIN_BASE_URL)
            } catch (_: Exception) {
                UrlUtils.fixUrl(rawSrc, MAIN_BASE_URL)
            }
            if (!epThumbnails.containsKey(num)) {
                epThumbnails[num] = decodedUrl
            }
        }

        val jsonThumbnails = Regex("""\\\"(?:thumbnails|episodeThumbnails)\\\":\{([^}]+)\}""").findAll(html)
        for (tm in jsonThumbnails) {
            val pairs = Regex("""\\\"(\d+)\\\":\\\"([^\\\"]+)\\\"""").findAll(tm.groupValues[1])
            for (p in pairs) {
                val num = p.groupValues[1].toIntOrNull() ?: continue
                if (!epThumbnails.containsKey(num)) {
                    val rawPath = p.groupValues[2]
                    val url = if (rawPath.contains("src=")) {
                        try {
                            val extracted = rawPath.substringAfter("src=").substringBefore("&")
                            val decoded = URLDecoder.decode(extracted, "UTF-8")
                            if (decoded.startsWith("http")) decoded else UrlUtils.fixUrl(decoded, MAIN_BASE_URL)
                        } catch (_: Exception) {
                            UrlUtils.fixUrl(rawPath, MAIN_BASE_URL)
                        }
                    } else {
                        UrlUtils.fixUrl(rawPath, MAIN_BASE_URL)
                    }
                    epThumbnails[num] = url
                }
            }
        }

        // Extract episode descriptions
        val epDescriptions = mutableMapOf<Int, String>()
        val descMatches = Regex("""\\\"episodeDescriptions\\\":\{([^}]+)\}""").findAll(html)
        for (dm in descMatches) {
            val pairs = Regex("""\\\"(\d+)\\\":\\\"([^\\\"]+)\\\"""").findAll(dm.groupValues[1])
            for (p in pairs) {
                val num = p.groupValues[1].toIntOrNull() ?: continue
                if (!epDescriptions.containsKey(num)) {
                    val text = p.groupValues[2]
                        .replace(Regex("""\\\""""), "\"")
                        .replace(Regex("""\\n"""), "\n")
                        .replace(Regex("""\\/"""), "/")
                    epDescriptions[num] = Parser.unescapeEntities(text, false).trim()
                }
            }
        }

        val cleanAnimeUrl = anime.url.substringBefore("#")
        val episodes = epTitles.map { (num, title) ->
            SEpisode.create().apply {
                url = "$cleanAnimeUrl#ep=$num"
                name = if (title.isBlank() || title.equals("Episode $num", ignoreCase = true)) {
                    "Episode $num"
                } else {
                    "Episode $num: $title"
                }
                episode_number = num.toFloat()
                if (showThumbnails) {
                    preview_url = epThumbnails[num] ?: anime.thumbnail_url
                }
                epDescriptions[num]?.let { summary = it }
            }
        }

        return episodes.sortedByDescending { it.episode_number }
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = withContext(Dispatchers.IO) {
        if (isTrialExpired) return@withContext emptyList()

        val animeId = Regex("""/anime/(\d+)""").find(episode.url)?.groupValues?.get(1) ?: return@withContext emptyList()
        val epNum = Regex("""#ep=(\d+)""").find(episode.url)?.groupValues?.get(1) ?: "1"
        val animeSlug = episode.url.substringAfter("/anime/$animeId/").substringBefore("#").ifBlank { "stream" }

        val hosters = listOf("sub", "dub").parallelCatchingFlatMap { lang ->
            val apiUrl = "$MAIN_BASE_URL/api/watch/streams?id=$animeId&ep=$epNum&lang=$lang"
            val streamReqHeaders = headers.newBuilder()
                .add("x-anikura-player", "1")
                .set("Referer", "$MAIN_BASE_URL/watch/$animeId/$animeSlug?ep=$epNum&lang=$lang")
                .build()

            val body = client.get(apiUrl, streamReqHeaders).use { it.body.string() }
            val json = JSONObject(body)
            val streams = json.optJSONArray("streams") ?: return@parallelCatchingFlatMap emptyList()
            buildList {
                for (i in 0 until streams.length()) {
                    val streamObj = streams.getJSONObject(i)
                    val streamUrl = streamObj.optString("url")
                    if (streamUrl.isBlank()) continue
                    val label = streamObj.optString("label").ifBlank { "Server ${i + 1} (${lang.uppercase()})" }
                    val fixedUrl = UrlUtils.fixUrl(streamUrl, MAIN_BASE_URL)
                    val tracksArray = streamObj.optJSONArray("tracks")?.toString() ?: "[]"
                    val thumbnailsUrl = streamObj.optString("thumbnailsUrl")
                        .takeIf { it.isNotBlank() }
                        ?.let { UrlUtils.fixUrl(it, MAIN_BASE_URL) }
                        .orEmpty()
                    val hosterPayload = JSONObject().apply {
                        put("url", fixedUrl)
                        put("label", label)
                        put("tracks", tracksArray)
                        if (thumbnailsUrl.isNotBlank()) put("thumbnailsUrl", thumbnailsUrl)
                    }.toString()

                    add(
                        Hoster(
                            hosterName = label,
                            hosterUrl = hosterPayload,
                        ),
                    )
                }
            }
        }

        val prefServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT
        hosters.sortedByDescending { it.hosterName.contains(prefServer, ignoreCase = true) }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        if (isTrialExpired) return emptyList()

        val hosterData = try {
            JSONObject(hoster.hosterUrl)
        } catch (_: Exception) {
            null
        }

        val streamUrl = hosterData?.optString("url") ?: hoster.hosterUrl
        val thumbnailsUrl = hosterData?.optString("thumbnailsUrl").orEmpty()
        val tracksJsonStr = hosterData?.optString("tracks") ?: "[]"
        val tracksJson = try {
            JSONArray(tracksJsonStr)
        } catch (_: Exception) {
            JSONArray()
        }

        val subtitleTracks = mutableListOf<Track>()
        for (i in 0 until tracksJson.length()) {
            val trackObj = tracksJson.getJSONObject(i)
            val trackUrl = trackObj.optString("url")
            val trackLabel = trackObj.optString("label").ifBlank { trackObj.optString("language", "Subtitle") }
            if (trackUrl.isNotBlank()) {
                subtitleTracks.add(Track(url = UrlUtils.fixUrl(trackUrl, MAIN_BASE_URL), lang = trackLabel))
            }
        }

        val streamHeaders = headers.newBuilder()
            .set("Referer", "$MAIN_BASE_URL/")
            .set("x-anikura-player", "1")
            .build()

        val rawVideos = try {
            if (streamUrl.contains(".m3u8")) {
                val videos = playlistUtils.extractFromHls(
                    playlistUrl = streamUrl,
                    referer = "$MAIN_BASE_URL/",
                    videoNameGen = { quality -> quality },
                    subtitleList = subtitleTracks,
                )
                if (videos.isNotEmpty()) {
                    videos
                } else {
                    listOf(
                        Video(
                            videoUrl = streamUrl,
                            videoTitle = "Default",
                            headers = streamHeaders,
                            subtitleTracks = subtitleTracks,
                        ),
                    )
                }
            } else {
                listOf(
                    Video(
                        videoUrl = streamUrl,
                        videoTitle = "Default",
                        headers = streamHeaders,
                        subtitleTracks = subtitleTracks,
                    ),
                )
            }
        } catch (_: Exception) {
            listOf(
                Video(
                    videoUrl = streamUrl,
                    videoTitle = "Default",
                    headers = streamHeaders,
                    subtitleTracks = subtitleTracks,
                ),
            )
        }

        val proxiedVideos = rawVideos.map { video ->
            val proxyInputUrl = if (video.videoUrl.contains(".m3u8", ignoreCase = true)) {
                if (video.videoUrl.contains(".m3u8?", ignoreCase = true) || video.videoUrl.endsWith(".m3u8", ignoreCase = true) || video.videoUrl.contains(".m3u8#", ignoreCase = true)) {
                    video.videoUrl
                } else {
                    "${video.videoUrl}#.m3u8"
                }
            } else {
                "${video.videoUrl}#.m3u8"
            }

            val proxied = m3u8Integration.processVideoList(
                listOf(
                    Video(
                        videoUrl = proxyInputUrl,
                        videoTitle = video.videoTitle,
                        subtitleTracks = video.subtitleTracks,
                        audioTracks = video.audioTracks,
                        headers = video.headers ?: streamHeaders,
                    ),
                ),
            ).firstOrNull() ?: video

            Video(
                videoUrl = proxied.videoUrl,
                videoTitle = video.videoTitle,
                subtitleTracks = proxied.subtitleTracks,
                audioTracks = proxied.audioTracks,
                headers = video.headers ?: streamHeaders,
                internalData = if (thumbnailsUrl.isNotBlank()) "$THUMBNAILS_PREFIX$thumbnailsUrl" else "",
            )
        }

        return proxiedVideos.sortVideos()
    }

    // ============================ Seek Previews ===========================
    override suspend fun fetchVideoThumbnails(video: Video): VideoThumbnails? = withContext(Dispatchers.IO) {
        val internal = video.internalData
        if (!internal.startsWith(THUMBNAILS_PREFIX)) return@withContext null
        val vttUrl = internal.removePrefix(THUMBNAILS_PREFIX).toHttpUrlOrNull() ?: return@withContext null
        val vttHeaders = headersBuilder().set("Referer", "$MAIN_BASE_URL/").build()
        network.client.get(vttUrl, vttHeaders).use { VideoThumbnails.fromVtt(it) }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val prefQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT

        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(prefQuality, ignoreCase = true) }
                .thenByDescending { it.resolution ?: 0 },
        )
    }

    private fun extractImageUrl(rawUrl: String?): String? {
        if (rawUrl.isNullOrBlank()) return null
        return try {
            if (rawUrl.contains("/api/media/image?u=")) {
                val encoded = rawUrl.substringAfter("/api/media/image?u=").substringBefore("&")
                URLDecoder.decode(encoded, "UTF-8")
            } else {
                UrlUtils.fixUrl(rawUrl, MAIN_BASE_URL)
            }
        } catch (_: Exception) {
            UrlUtils.fixUrl(rawUrl, MAIN_BASE_URL)
        }
    }

    private fun extractDescription(html: String, doc: Document): String {
        // 1. Next.js RSC un-truncated text: \"text\":\"...\",\"limit\":160
        val rscText = Regex("""\\\"text\\\":\\\"([^$][^\"]+)\\\",\\\"limit\\\":160""").find(html)?.groupValues?.get(1)
            ?.replace(Regex("""\\\""""), "\"")
            ?.replace(Regex("""\\n"""), "\n")
            ?.replace(Regex("""\\/"""), "/")
            ?.let { Parser.unescapeEntities(it, false).trim() }

        if (!rscText.isNullOrBlank() && !isGenericCatalogDesc(rscText)) {
            return rscText
        }

        // 2. Standalone RSC string push: self.__next_f.push([1,"\"...\""])
        val pushMatches = Regex("""self\.__next_f\.push\(\[1,\"(.*?)\"\]\)""").findAll(html)
        for (m in pushMatches) {
            val p = m.groupValues[1]
            if (p.startsWith("\\\"") && p.length > 100) {
                val cleaned = p.removePrefix("\\\"").removeSuffix("\\\"")
                    .replace(Regex("""\\\""""), "\"")
                    .replace(Regex("""\\n"""), "\n")
                    .replace(Regex("""\\u003cbr\\u003e"""), "\n")
                    .replace(Regex("""\\/"""), "/")
                    .let { Parser.unescapeEntities(it, false).trim() }

                if (!cleaned.startsWith("{") && !cleaned.startsWith("[") && !isGenericCatalogDesc(cleaned)) {
                    return cleaned
                }
            }
        }

        // 3. DOM paragraph inside Description section
        val domP = doc.selectFirst("p.text-cloud, p.whitespace-pre-line, section:has(h2:contains(Description)) p")?.let { p ->
            val clone = p.clone()
            clone.select("button, svg").remove()
            clone.text().trim()
        }

        if (!domP.isNullOrBlank() && !isGenericCatalogDesc(domP)) {
            return domP
        }

        // 4. Fallback: <meta name="description"> if not generic
        val metaDesc = Regex("""<meta[^>]+name="description"[^>]+content="([^"]+)"""").find(html)?.groupValues?.get(1)
            ?.let { Parser.unescapeEntities(it, false).trim() }

        if (!metaDesc.isNullOrBlank() && !isGenericCatalogDesc(metaDesc)) {
            return metaDesc
        }

        return ""
    }

    private fun isGenericCatalogDesc(text: String): Boolean = (text.contains("on Anikura", ignoreCase = true) && text.contains("anime discovery catalog", ignoreCase = true)) ||
        text.contains("Discover Everything Only on Anikura", ignoreCase = true)

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addSwitchPreference(
            key = PREF_SHOW_THUMBNAILS_KEY,
            title = PREF_SHOW_THUMBNAILS_TITLE,
            summary = PREF_SHOW_THUMBNAILS_SUMMARY,
            default = PREF_SHOW_THUMBNAILS_DEFAULT,
        )
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred Server",
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
            entries = listOf("AniKoto", "AniBD", "KAA"),
            entryValues = listOf("AniKoto", "AniBD", "KAA"),
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred Quality",
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
            entries = listOf("1080p", "720p", "480p", "360p"),
            entryValues = listOf("1080", "720", "480", "360"),
        )
    }

    companion object {
        const val MAIN_BASE_URL = "https://anikura.club"
        const val EXPIRED_BASE_URL = "https://cdn.dribbble.com/userupload/23193562/file/original-01678fc58a3e26f5817db853432cd78a.png?resize=752x&vertical=center"

        // 5-day trial period from today (2026-09-21)
        private const val TRIAL_START_TIMESTAMP = 1789961660000L
        private const val TRIAL_DURATION_MS = 5L * 24 * 60 * 60 * 1000L // 5 days
        private const val TRIAL_EXPIRATION_TIMESTAMP = TRIAL_START_TIMESTAMP + TRIAL_DURATION_MS

        private const val PREF_SHOW_THUMBNAILS_KEY = "pref_show_thumbnails"
        private const val PREF_SHOW_THUMBNAILS_TITLE = "Show episode thumbnails"
        private const val PREF_SHOW_THUMBNAILS_SUMMARY = "Fetch and display preview images in the episode list."
        private const val PREF_SHOW_THUMBNAILS_DEFAULT = true

        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "AniKoto"
        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private const val THUMBNAILS_PREFIX = "vtt:"
    }
}
