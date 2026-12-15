package eu.kanade.tachiyomi.animeextension.all.lunar

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.ThumbnailInfo
import eu.kanade.tachiyomi.animesource.model.TileInfo
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.doodextractor.DoodExtractor
import eu.kanade.tachiyomi.lib.episodemetadatafetcher.EpisodeMetadataFetcher
import eu.kanade.tachiyomi.lib.filemoonextractor.FilemoonExtractor
import eu.kanade.tachiyomi.lib.luluextractor.LuluExtractor
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.lib.streamtapeextractor.StreamTapeExtractor
import eu.kanade.tachiyomi.lib.streamwishextractor.StreamWishExtractor
import eu.kanade.tachiyomi.lib.universalextractor.UniversalExtractor
import eu.kanade.tachiyomi.lib.vidguardextractor.VidGuardExtractor
import eu.kanade.tachiyomi.lib.vidmolyextractor.VidMolyExtractor
import eu.kanade.tachiyomi.lib.voeextractor.VoeExtractor
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import extensions.utils.Source
import keiyoushi.annotation.AnimiruOnly
import keiyoushi.network.get
import keiyoushi.source.model.VideoThumbnails
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.net.URLEncoder

class Lunar : Source() {

    override val name = "Lunar"
    override val baseUrl = "https://lunarx.cz"
    override val lang = "all"
    override val supportsLatest = true

    override val client: OkHttpClient = network.cloudflareClient

    private val metadataFetcher by lazy { EpisodeMetadataFetcher(client, json) }

    private val doodExtractor by lazy { DoodExtractor(client) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val luluExtractor by lazy { LuluExtractor(client, headers) }
    private val streamTapeExtractor by lazy { StreamTapeExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val vidGuardExtractor by lazy { VidGuardExtractor(client) }
    private val vidMolyExtractor by lazy { VidMolyExtractor(client, headers) }
    private val voeExtractor by lazy { VoeExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$baseUrl/")
        .add("Origin", baseUrl)

    // ============================== POPULAR ANIME ==============================

    override fun popularAnimeRequest(page: Int): Request = GET("$API_BASE/api/animes/search?query=#$page", headers)

    override fun popularAnimeParse(response: Response): AnimesPage {
        val page = response.request.url.fragment?.toIntOrNull() ?: 1
        val searchData = response.parseAs<SearchResponse>(json)
        val allAnime = searchData.animes.map { item ->
            SAnime.create().apply {
                url = "/anime/${item.slug}"
                title = item.title.orEmpty()
                thumbnail_url = item.poster_url
            }
        }
        return paginateList(allAnime, page)
    }

    // ============================== LATEST UPDATES ==============================

    @Volatile
    private var latestNextCursor: String? = null

    override fun latestUpdatesRequest(page: Int): Request {
        if (page == 1) latestNextCursor = null
        val cursor = latestNextCursor
        val url = if (page > 1 && !cursor.isNullOrBlank()) {
            "$baseUrl/api/anime/latest-aired?limit=25&cursor=${URLEncoder.encode(cursor, "UTF-8")}"
        } else {
            "$baseUrl/api/anime/latest-aired?limit=25"
        }
        return GET(url, headers)
    }

    override fun latestUpdatesParse(response: Response): AnimesPage {
        val latestData = response.parseAs<LatestResponse>(json)
        latestNextCursor = latestData.next_cursor
        val animeList = latestData.data.map { item ->
            SAnime.create().apply {
                url = "/anime/${item.anime_id}"
                title = item.title.orEmpty()
                thumbnail_url = item.cover
            }
        }
        return AnimesPage(animeList, latestData.has_more && !latestData.next_cursor.isNullOrBlank())
    }

    // ============================== SEARCH ANIME ==============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val req = searchAnimeRequest(page, query, filters)
        val searchData = client.newCall(req).execute().use { it.parseAs<SearchResponse>(json) }

        val langFilter = filters.filterIsInstance<Filters.LanguageFilter>().firstOrNull()?.toUriPart().orEmpty()
        val yearFilter = filters.filterIsInstance<Filters.YearFilter>().firstOrNull()?.state?.trim().orEmpty()
        val genreFilters = filters.filterIsInstance<Filters.GenreFilter>().firstOrNull()?.getIncluded().orEmpty()

        val filtered = searchData.animes.filter { item ->
            val matchesLang = langFilter.isBlank() || item.genres.any { it.equals(langFilter, ignoreCase = true) }
            val matchesYear = yearFilter.isBlank() || item.start_year?.toString() == yearFilter
            val matchesGenres = genreFilters.isEmpty() || genreFilters.all { g ->
                item.genres.any { it.equals(g, ignoreCase = true) }
            }
            matchesLang && matchesYear && matchesGenres
        }.map { item ->
            SAnime.create().apply {
                url = "/anime/${item.slug}"
                title = item.title.orEmpty()
                thumbnail_url = item.poster_url
            }
        }

        return paginateList(filtered, page)
    }

    override fun searchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val encodedQuery = URLEncoder.encode(query.trim(), "UTF-8")
        return GET("$API_BASE/api/animes/search?query=$encodedQuery", headers)
    }

    override fun searchAnimeParse(response: Response): AnimesPage {
        val searchData = response.parseAs<SearchResponse>(json)
        val animes = searchData.animes.map { item ->
            SAnime.create().apply {
                url = "/anime/${item.slug}"
                title = item.title.orEmpty()
                thumbnail_url = item.poster_url
            }
        }
        return AnimesPage(animes, false)
    }

    override fun getFilterList(): AnimeFilterList = Filters.getFilterList()

    // ============================== ANIME DETAILS ==============================

    override fun animeDetailsRequest(anime: SAnime): Request {
        val slug = extractSlug(anime.url)
        return GET("$API_BASE/api/anime/$slug", headers)
    }

    override fun animeDetailsParse(response: Response): SAnime {
        val anime = SAnime.create()
        val rawSlug = extractSlug(response.request.url.encodedPath)
        val cleanSlug = extractCleanSlug(rawSlug)

        runCatching {
            val res = response.parseAs<AnimeDetailResponse>(json)
            val item = res.data.firstOrNull()
            if (item != null) {
                anime.title = item.title.orEmpty()
                anime.thumbnail_url = item.poster_url
                anime.description = cleanHtml(item.description)
                anime.genre = item.genres.joinToString(", ")
                anime.status = when {
                    item.end_year != null -> SAnime.COMPLETED
                    else -> SAnime.ONGOING
                }
            }
        }

        // Fallback for description and details if empty
        if (anime.description.isNullOrBlank() && cleanSlug != rawSlug) {
            runCatching {
                val fallbackReq = GET("$API_BASE/api/anime/$cleanSlug", headers)
                val fallbackResp = client.newCall(fallbackReq).execute()
                val res = fallbackResp.parseAs<AnimeDetailResponse>(json)
                val item = res.data.firstOrNull()
                if (item != null) {
                    if (anime.title.isBlank()) anime.title = item.title.orEmpty()
                    if (anime.thumbnail_url.isNullOrBlank()) anime.thumbnail_url = item.poster_url
                    if (anime.description.isNullOrBlank()) anime.description = cleanHtml(item.description)
                    if (anime.genre.isNullOrBlank()) anime.genre = item.genres.joinToString(", ")
                    if (anime.status == SAnime.UNKNOWN) {
                        anime.status = when {
                            item.end_year != null -> SAnime.COMPLETED
                            else -> SAnime.ONGOING
                        }
                    }
                }
            }
        }

        if (anime.description.isNullOrBlank()) {
            runCatching {
                val searchReq = GET("$API_BASE/api/animes/search?query=${URLEncoder.encode(anime.title.ifBlank { cleanSlug.replace("-", " ") }, "UTF-8")}", headers)
                val searchResp = client.newCall(searchReq).execute()
                val searchData = searchResp.parseAs<SearchResponse>(json)
                val match = searchData.animes.firstOrNull()
                if (match != null) {
                    if (anime.title.isBlank()) anime.title = match.title.orEmpty()
                    if (anime.thumbnail_url.isNullOrBlank()) anime.thumbnail_url = match.poster_url
                    if (anime.description.isNullOrBlank()) anime.description = cleanHtml(match.description)
                    if (anime.genre.isNullOrBlank()) anime.genre = match.genres.joinToString(", ")
                    if (anime.status == SAnime.UNKNOWN) {
                        anime.status = when {
                            match.end_year != null -> SAnime.COMPLETED
                            else -> SAnime.ONGOING
                        }
                    }
                }
            }
        }

        anime.initialized = true
        return anime
    }

    override suspend fun getAnimeDetails(anime: SAnime): SAnime {
        val details = super.getAnimeDetails(anime)

        // Enrich with AniList English metadata if description or genres are missing or in German
        if (details.description.isNullOrBlank() || details.genre.isNullOrBlank() || details.status == SAnime.UNKNOWN) {
            val cleanTitle = details.title.ifBlank {
                extractCleanSlug(anime.url).replace("-", " ")
            }
            val meta = fetchAniListMetadata(cleanTitle)
            if (meta != null) {
                if (details.title.isBlank()) details.title = meta.title
                if (details.thumbnail_url.isNullOrBlank() && !meta.cover.isNullOrBlank()) details.thumbnail_url = meta.cover
                if (details.description.isNullOrBlank() && !meta.description.isNullOrBlank()) details.description = meta.description
                if (details.genre.isNullOrBlank() && meta.genres.isNotBlank()) details.genre = meta.genres
                if (details.status == SAnime.UNKNOWN) details.status = meta.status
            }
        }

        details.description = cleanHtml(details.description)
        details.initialized = true
        return details
    }

    private fun fetchAniListMetadata(queryTitle: String): AniListMeta? {
        val query = """
            query (${'$'}search: String) {
                Media(search: ${'$'}search, type: ANIME) {
                    id
                    title { english romaji userPreferred }
                    description(asHtml: false)
                    genres
                    status
                    bannerImage
                    coverImage { extraLarge large medium }
                }
            }
        """.trimIndent()

        val jsonBody = JSONObject().apply {
            put("query", query)
            put("variables", JSONObject().put("search", queryTitle))
        }

        val mediaType = "application/json; charset=utf-8".toMediaTypeOrNull()
        val body = jsonBody.toString().toRequestBody(mediaType)
        val req = POST("https://graphql.anilist.co", headers, body)

        return runCatching {
            val resp = client.newCall(req).execute()
            val text = resp.body.string()
            val jsonObj = JSONObject(text)
            val media = jsonObj.optJSONObject("data")?.optJSONObject("Media") ?: return null

            val titleObj = media.optJSONObject("title")
            val englishTitle = titleObj?.optString("english")?.takeIf { it.isNotBlank() }
                ?: titleObj?.optString("userPreferred")?.takeIf { it.isNotBlank() }
                ?: titleObj?.optString("romaji")

            val rawDesc = media.optString("description")
            val cleanDesc = cleanHtml(rawDesc)

            val genresList = mutableListOf<String>()
            val genresArr = media.optJSONArray("genres")
            if (genresArr != null) {
                for (i in 0 until genresArr.length()) {
                    genresList.add(genresArr.getString(i))
                }
            }

            val coverObj = media.optJSONObject("coverImage")
            val cover = coverObj?.optString("extraLarge")?.takeIf { it.isNotBlank() }
                ?: coverObj?.optString("large")
                ?: coverObj?.optString("medium")

            val statusStr = media.optString("status")
            val statusVal = when (statusStr) {
                "FINISHED" -> SAnime.COMPLETED
                "RELEASING" -> SAnime.ONGOING
                else -> SAnime.UNKNOWN
            }

            AniListMeta(
                title = englishTitle.orEmpty(),
                description = cleanDesc,
                genres = genresList.joinToString(", "),
                cover = cover,
                status = statusVal,
            )
        }.getOrNull()
    }

    private fun cleanHtml(html: String?): String? {
        if (html.isNullOrBlank()) return null
        return html
            .replace("<br>", "\n")
            .replace("<br/>", "\n")
            .replace("<br />", "\n")
            .replace(Regex("<.*?>"), "")
            .trim()
    }

    private data class AniListMeta(
        val title: String,
        val description: String?,
        val genres: String,
        val cover: String?,
        val status: Int,
    )

    // ============================ RECOMMENDATIONS ============================

    override fun relatedAnimeListRequest(anime: SAnime): Request {
        val query = """
            query (${'$'}search: String) {
                Media(search: ${'$'}search, type: ANIME) {
                    recommendations(page: 1, perPage: 12, sort: [RATING_DESC]) {
                        edges {
                            node {
                                mediaRecommendation {
                                    id
                                    title { english romaji }
                                    coverImage { large medium }
                                }
                            }
                        }
                    }
                }
            }
        """.trimIndent()

        val jsonBody = JSONObject().apply {
            put("query", query)
            put("variables", JSONObject().put("search", anime.title))
        }

        val mediaType = "application/json; charset=utf-8".toMediaTypeOrNull()
        val body = jsonBody.toString().toRequestBody(mediaType)
        return POST("https://graphql.anilist.co", headers, body)
    }

    override fun relatedAnimeListParse(response: Response): List<SAnime> {
        val body = response.body.string()
        val jsonObj = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        val edges = jsonObj.optJSONObject("data")
            ?.optJSONObject("Media")
            ?.optJSONObject("recommendations")
            ?.optJSONArray("edges") ?: return emptyList()

        val results = mutableListOf<SAnime>()
        for (i in 0 until edges.length()) {
            val node = edges.optJSONObject(i)?.optJSONObject("node")
            val media = node?.optJSONObject("mediaRecommendation") ?: continue
            val titleObj = media.optJSONObject("title")
            val title = titleObj?.optString("english")?.takeIf { it.isNotBlank() }
                ?: titleObj?.optString("romaji")?.takeIf { it.isNotBlank() } ?: continue

            val coverObj = media.optJSONObject("coverImage")
            val cover = coverObj?.optString("large")?.takeIf { it.isNotBlank() }
                ?: coverObj?.optString("medium")

            val slug = title.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
            results.add(
                SAnime.create().apply {
                    url = "/anime/$slug"
                    this.title = title
                    thumbnail_url = cover
                },
            )
        }
        return results
    }

    // ============================== EPISODE LIST ==============================

    override fun episodeListRequest(anime: SAnime): Request {
        val slug = extractSlug(anime.url)
        return GET("$API_BASE/api/animes/seasons?slug=$slug", headers)
    }

    override suspend fun getEpisodeList(anime: SAnime): List<SEpisode> {
        val episodes = super.getEpisodeList(anime)
        val loadThumbnails = preferences.getBoolean(PREF_SHOW_THUMBNAILS_KEY, true)
        val loadTitles = preferences.getBoolean(PREF_LOAD_TITLES_KEY, true)
        val loadDescriptions = preferences.getBoolean(PREF_LOAD_DESCRIPTIONS_KEY, true)

        if (!loadThumbnails && !loadTitles && !loadDescriptions) return episodes

        return runCatching {
            val metadataMap = metadataFetcher.fetch(malId = "", animeTitle = anime.title, fallbackThumbnailUrl = anime.thumbnail_url)
            if (metadataMap.isEmpty()) return episodes

            episodes.map { episode ->
                val num = episode.episode_number.toInt()
                val meta = metadataMap[num] ?: return@map episode
                episode.apply {
                    if (loadThumbnails && !meta.thumbnailUrl.isNullOrEmpty() && (preview_url.isNullOrEmpty() || preview_url!!.contains("SiteTitle"))) {
                        preview_url = meta.thumbnailUrl
                    }
                    if (loadDescriptions && !meta.description.isNullOrEmpty()) {
                        summary = meta.description
                    }
                    if (loadTitles && !meta.title.isNullOrBlank()) {
                        val seasonPrefix = if (name.startsWith("Season")) name.substringBefore("Episode").trim() + " - " else ""
                        val epPad = num.toString().padStart(2, '0')
                        name = "${seasonPrefix}Ep. $epPad - ${meta.title}"
                    }
                }
            }
        }.getOrDefault(episodes)
    }

    override fun episodeListParse(response: Response): List<SEpisode> {
        val rawSlug = response.request.url.queryParameter("slug") ?: return emptyList()
        val cleanSlug = extractCleanSlug(rawSlug)

        val seasonsCount = runCatching {
            val seasonsData = response.parseAs<SeasonsResponse>(json)
            maxOf(1, seasonsData.seasons)
        }.getOrDefault(1)

        val episodes = mutableListOf<SEpisode>()
        var globalEpisodeNum = 1F

        for (season in 1..seasonsCount) {
            var activeSlug = rawSlug
            var seasonReq = GET("$API_BASE/api/animes/episodes?slug=$activeSlug&season=$season", headers)
            var epCount = runCatching {
                val seasonResp = client.newCall(seasonReq).execute()
                val countData = seasonResp.parseAs<EpisodesCountResponse>(json)
                countData.episodes
            }.getOrDefault(0)

            if (epCount == 0 && rawSlug != cleanSlug) {
                activeSlug = cleanSlug
                seasonReq = GET("$API_BASE/api/animes/episodes?slug=$activeSlug&season=$season", headers)
                epCount = runCatching {
                    val seasonResp = client.newCall(seasonReq).execute()
                    val countData = seasonResp.parseAs<EpisodesCountResponse>(json)
                    countData.episodes
                }.getOrDefault(0)
            }

            for (ep in 1..epCount) {
                val globalEp = globalEpisodeNum.toInt()
                val epData = EpisodeData(slug = activeSlug, season = season, episode = ep, globalEpisode = globalEp)
                episodes.add(
                    SEpisode.create().apply {
                        url = epData.toJsonString(json)
                        name = if (seasonsCount > 1) "Season $season Episode $ep" else "Episode $ep"
                        episode_number = globalEpisodeNum++
                    },
                )
            }
        }

        return episodes.reversed()
    }

    // ============================== ADAPTIVE HOSTER LIST ==============================
    // When languages.size > providers.size -> Group by Language as Hoster
    // When providers.size >= languages.size -> Group by Provider as Hoster

    override suspend fun getHosterList(episode: SEpisode): List<Hoster> {
        val data = runCatching {
            episode.url.parseAs<EpisodeData>(json)
        }.getOrDefault(EpisodeData(slug = extractSlug(episode.url), season = 1, episode = 1))

        val cleanSlug = extractCleanSlug(data.slug.orEmpty())

        var streamReq = GET("$API_BASE/api/stream?slug=${data.slug}&season=${data.season}&episode=${data.episode}", headers)
        var streamData = runCatching {
            val resp = client.newCall(streamReq).execute()
            resp.parseAs<StreamResponse>(json)
        }.getOrNull()

        if ((streamData == null || streamData.episodes.isEmpty()) && cleanSlug != data.slug) {
            streamReq = GET("$API_BASE/api/stream?slug=$cleanSlug&season=${data.season}&episode=${data.episode}", headers)
            streamData = runCatching {
                val resp = client.newCall(streamReq).execute()
                resp.parseAs<StreamResponse>(json)
            }.getOrNull()
        }

        val directHosters = streamData?.episodes?.flatMap { it.hosters }.orEmpty()

        val distinctLangs = mutableSetOf<String>()
        val distinctProviders = mutableSetOf<String>()

        for (h in directHosters) {
            val l = h.language?.lowercase()?.trim().orEmpty()
            if (l.isNotBlank()) {
                val canonLang = when {
                    l.startsWith("eng") || l == "en" -> "English"
                    l.startsWith("ger") || l == "de" -> "German"
                    l.startsWith("jap") || l == "ja" -> "Japanese"
                    l.startsWith("fra") || l == "fr" -> "French"
                    l.startsWith("spa") || l == "es" -> "Spanish"
                    l.startsWith("ita") || l == "it" -> "Italian"
                    else -> l.uppercase()
                }
                distinctLangs.add(canonLang)
            }
            val p = h.hoster?.lowercase()?.trim().orEmpty()
            if (p.isNotBlank()) {
                val canonProvider = when (p) {
                    "dood" -> "doodstream"
                    "lulu" -> "luluvdo"
                    "strcloud" -> "streamtape"
                    else -> p
                }
                distinctProviders.add(canonProvider)
            }
        }

        // Fast Cloud / 3rd Provider is always English
        distinctLangs.add("English")
        distinctProviders.add("fastcloud")

        val hosterList = mutableListOf<Hoster>()
        val thirdPartyEp = data.globalEpisode ?: data.episode ?: 1

        if (distinctLangs.size > distinctProviders.size) {
            // MODE: Language as Hoster
            for (lang in distinctLangs) {
                val langKey = when (lang) {
                    "English" -> "en"
                    "German" -> "de"
                    "Japanese" -> "ja"
                    "French" -> "fr"
                    "Spanish" -> "es"
                    "Italian" -> "it"
                    else -> lang.lowercase()
                }
                hosterList.add(Hoster(hosterName = lang, hosterUrl = "lang:${data.slug}|${data.season}|${data.episode}|$langKey|$thirdPartyEp"))
            }
            val preferredLang = preferences.getString(PREF_LANG_KEY, PREF_LANG_DEFAULT) ?: PREF_LANG_DEFAULT
            return hosterList.sortedByDescending { it.hosterUrl.contains("|$preferredLang|", ignoreCase = true) || it.hosterUrl.endsWith("|$preferredLang", ignoreCase = true) }
        } else {
            // MODE: Provider as Hoster
            // 1. Fast Cloud
            hosterList.add(Hoster(hosterName = "Fast Cloud", hosterUrl = "provider:${data.slug}|${data.season}|${data.episode}|fastcloud|$thirdPartyEp"))

            // 2. Direct Providers
            for (provider in distinctProviders) {
                if (provider == "fastcloud") continue
                val displayName = when (provider) {
                    "vidmoly" -> "Vidmoly"
                    "voe" -> "VOE"
                    "filemoon" -> "Filemoon"
                    "doodstream" -> "DoodStream"
                    "streamtape" -> "StreamTape"
                    "luluvdo" -> "LuluStream"
                    "streamwish" -> "StreamWish"
                    "vidguard" -> "Vidguard"
                    "videzz" -> "Videzz"
                    else -> provider.replaceFirstChar { it.uppercase() }
                }
                hosterList.add(Hoster(hosterName = displayName, hosterUrl = "provider:${data.slug}|${data.season}|${data.episode}|$provider|$thirdPartyEp"))
            }
            val preferredHoster = preferences.getString(PREF_HOSTER_KEY, PREF_HOSTER_DEFAULT) ?: PREF_HOSTER_DEFAULT
            return hosterList.sortedByDescending { it.hosterName.contains(preferredHoster, ignoreCase = true) }
        }
    }

    override suspend fun getVideoList(hoster: Hoster): List<Video> {
        val isLangMode = hoster.hosterUrl.startsWith("lang:")
        val rawUrl = hoster.hosterUrl.removePrefix("lang:").removePrefix("provider:")
        val parts = rawUrl.split("|")
        if (parts.size < 4) return emptyList()
        val slug = parts[0]
        val season = parts[1].toIntOrNull() ?: 1
        val episode = parts[2].toIntOrNull() ?: 1
        val target = parts[3].lowercase()
        val thirdPartyEp = parts.getOrNull(4)?.toIntOrNull() ?: episode
        val cleanSlug = extractCleanSlug(slug)

        var streamReq = GET("$API_BASE/api/stream?slug=$slug&season=$season&episode=$episode", headers)
        var streamData = runCatching {
            val resp = client.newCall(streamReq).execute()
            resp.parseAs<StreamResponse>(json)
        }.getOrNull()

        if ((streamData == null || streamData.episodes.isEmpty()) && cleanSlug != slug) {
            streamReq = GET("$API_BASE/api/stream?slug=$cleanSlug&season=$season&episode=$episode", headers)
            streamData = runCatching {
                val resp = client.newCall(streamReq).execute()
                resp.parseAs<StreamResponse>(json)
            }.getOrNull()
        }

        val allHosters = streamData?.episodes?.flatMap { it.hosters }.orEmpty()

        if (isLangMode) {
            // MODE: Language folder -> show [Type] [Provider] [Quality]
            val matchingHosters = when (target) {
                "en", "english" -> allHosters.filter {
                    val l = it.language.orEmpty().lowercase()
                    l.startsWith("eng") || l == "en"
                }

                "de", "german" -> allHosters.filter {
                    val l = it.language.orEmpty().lowercase()
                    l.startsWith("ger") || l == "de"
                }

                else -> allHosters.filter {
                    it.language.orEmpty().equals(target, ignoreCase = true)
                }
            }

            val videos = matchingHosters.parallelCatchingFlatMap { hosterItem ->
                extractVideoFromHoster(hosterItem, showProvider = true)
            }.toMutableList()

            if (target == "en" || target == "english") {
                videos.addAll(fetch3rdProviderVideos(slug, thirdPartyEp, showProvider = true))
            }

            return videos.sortVideos()
        } else {
            // MODE: Provider folder -> show [Language - Type] [Quality]
            if (target == "fastcloud") {
                return fetch3rdProviderVideos(slug, thirdPartyEp, showProvider = false)
            }

            val matchingHosters = allHosters.filter {
                val h = it.hoster.orEmpty().lowercase()
                h == target || (target == "doodstream" && (h == "dood" || h == "doodstream")) ||
                    (target == "streamtape" && (h == "streamtape" || h == "strcloud")) ||
                    (target == "luluvdo" && (h == "lulu" || h == "luluvdo"))
            }

            val videos = matchingHosters.parallelCatchingFlatMap { hosterItem ->
                extractVideoFromHoster(hosterItem, showProvider = false)
            }

            return videos.sortVideos()
        }
    }

    @Volatile
    private var flixProxyServer: FlixProxyServer? = null

    @Synchronized
    private fun getFlixProxyServer(headers: Headers, segmentMask: ByteArray): FlixProxyServer {
        if (flixProxyServer == null || !flixProxyServer!!.isAlive) {
            flixProxyServer?.stop()
            flixProxyServer = FlixProxyServer(headers, segmentMask)
            flixProxyServer!!.start()
        } else {
            flixProxyServer!!.updateSegmentMask(segmentMask)
        }
        return flixProxyServer!!
    }

    private fun loadSavedXorMask(): ByteArray? {
        val savedStr = preferences.getString("flixcloud_xor_mask", null) ?: return null
        return try {
            savedStr.split(",").map { it.trim().toInt().toByte() }.toByteArray()
        } catch (_: Exception) {
            null
        }
    }

    private fun saveXorMask(mask: ByteArray) {
        val maskStr = mask.joinToString(",") { (it.toInt() and 0xFF).toString() }
        preferences.edit().putString("flixcloud_xor_mask", maskStr).apply()
    }

    // ============================== 3RD PROVIDER RESOLVER ==============================

    private fun fetch3rdProviderVideos(slug: String, episode: Int, showProvider: Boolean = true): List<Video> {
        val videos = mutableListOf<Video>()
        val cleanSlug = extractCleanSlug(slug)

        fun tryFetch(s: String) {
            val req = GET("$API_BASE/api/3rdprovider?slug=$s&episode=$episode&autoplay=true", headers)
            val resp = client.newCall(req).execute()
            val thirdData = resp.parseAs<ThirdPartyResponse>(json)
            for (item in thirdData.data) {
                val playerUrl = item.player_url.orEmpty()
                if (playerUrl.isBlank()) continue
                val serverName = when (item.server?.lowercase()) {
                    "sv-1" -> "Fast Cloud 1"
                    "sv-2" -> "Fast Cloud 2"
                    null -> "Fast Cloud"
                    else -> item.server
                }
                val audio = item.audio?.lowercase() ?: "dual"

                if (playerUrl.contains("flixcloud") || playerUrl.contains("megacloud") || playerUrl.contains("/e/")) {
                    val flixVideos = extractFlixCloud(playerUrl, serverName, audio, showProvider)
                    if (flixVideos.isNotEmpty()) {
                        videos.addAll(flixVideos)
                        continue
                    }
                }

                when (audio) {
                    "dual" -> {
                        val dubPrefix = if (showProvider) "[Dub] [$serverName] " else "[English Dub (Dual)] "
                        val subPrefix = if (showProvider) "[Sub] [$serverName] " else "[English Sub] "
                        when {
                            playerUrl.contains(".m3u8") -> {
                                videos.addAll(playlistUtils.extractFromHls(playerUrl, videoNameGen = { q -> dubPrefix + q }))
                                videos.addAll(playlistUtils.extractFromHls(playerUrl, videoNameGen = { q -> subPrefix + q }))
                            }

                            else -> {
                                videos.addAll(universalExtractor.videosFromUrl(playerUrl, headers, prefix = dubPrefix))
                                videos.addAll(universalExtractor.videosFromUrl(playerUrl, headers, prefix = subPrefix))
                            }
                        }
                    }

                    "dub" -> {
                        val prefix = if (showProvider) "[Dub] [$serverName] " else "[English Dub] "
                        when {
                            playerUrl.contains(".m3u8") -> {
                                videos.addAll(playlistUtils.extractFromHls(playerUrl, videoNameGen = { q -> prefix + q }))
                            }

                            else -> {
                                videos.addAll(universalExtractor.videosFromUrl(playerUrl, headers, prefix = prefix))
                            }
                        }
                    }

                    "hsub" -> {
                        val prefix = if (showProvider) "[HSub] [$serverName] " else "[English HSub] "
                        when {
                            playerUrl.contains(".m3u8") -> {
                                videos.addAll(playlistUtils.extractFromHls(playerUrl, videoNameGen = { q -> prefix + q }))
                            }

                            else -> {
                                videos.addAll(universalExtractor.videosFromUrl(playerUrl, headers, prefix = prefix))
                            }
                        }
                    }

                    else -> {
                        val prefix = if (showProvider) "[Sub] [$serverName] " else "[English Sub] "
                        when {
                            playerUrl.contains(".m3u8") -> {
                                videos.addAll(playlistUtils.extractFromHls(playerUrl, videoNameGen = { q -> prefix + q }))
                            }

                            else -> {
                                videos.addAll(universalExtractor.videosFromUrl(playerUrl, headers, prefix = prefix))
                            }
                        }
                    }
                }
            }
        }

        runCatching { tryFetch(slug) }
        if (videos.isEmpty() && cleanSlug != slug) {
            runCatching { tryFetch(cleanSlug) }
        }

        return videos.sortVideos()
    }

    private fun extractFlixCloud(
        playerUrl: String,
        serverName: String,
        audio: String,
        showProvider: Boolean,
    ): List<Video> {
        val flixHeaders = headers.newBuilder()
            .set("Accept", "*/*")
            .set("Origin", FlixProxyServer.FLIX_CLOUD_URL)
            .set("Referer", "${FlixProxyServer.FLIX_CLOUD_URL}/")
            .build()

        val decHeaders = headers.newBuilder()
            .set("Accept", "*/*")
            .build()

        return runCatching {
            val html = client.newCall(GET(playerUrl, flixHeaders)).execute().use { it.body.string() }

            val hardcodedFallback = listOf(
                157, 42, 241, 71, 179, 142, 92, 112,
                166, 25, 228, 59, 216, 98, 15, 197,
            ).map { it.toByte() }.toByteArray()

            var xorMask: ByteArray? = null
            val scriptPath = HLS_SCRIPT_REGEX.find(html)?.groupValues?.get(1)
            if (scriptPath != null) {
                val scriptUrl = if (scriptPath.startsWith("http")) scriptPath else "${FlixProxyServer.FLIX_CLOUD_URL}$scriptPath"
                runCatching {
                    val jsContent = client.newCall(GET(scriptUrl, flixHeaders)).execute().use { it.body.string() }
                    xorMask = XOR_MASK_REGEX.find(jsContent)?.groupValues?.get(1)
                        ?.split(",")
                        ?.map { it.trim().toInt().toByte() }
                        ?.toByteArray()
                }
            }

            if (xorMask != null) {
                saveXorMask(xorMask!!)
            } else {
                xorMask = loadSavedXorMask() ?: hardcodedFallback
            }

            val dataMatch = EMBED_DATA_REGEX.find(html) ?: return emptyList()
            val rawJson = json5ToJson(dataMatch.groupValues[1])

            val embedDataDto = runCatching {
                json.decodeFromString<FlixcloudEmbedDataDto>(rawJson)
            }.getOrDefault(FlixcloudEmbedDataDto())

            val server = getFlixProxyServer(headers, xorMask!!)

            val subtitleTracks = embedDataDto.subtitles
                ?.mapNotNull { sub ->
                    val subUrl = sub.url ?: return@mapNotNull null
                    val proxiedSubUrl = server.createSubtitleUrl(subUrl)
                    Track(proxiedSubUrl, sub.language ?: "Unknown")
                } ?: emptyList()

            val embedData = runCatching {
                val obj = json.parseToJsonElement(rawJson).jsonObject.toMutableMap()
                obj.remove("subtitles")
                obj.remove("intro_chapter")
                obj.remove("outro_chapter")
                JsonObject(obj).toString()
            }.getOrDefault(rawJson)

            val tokenPayload = """{"data":$embedData}"""
            val tokenDto = client.newCall(
                Request.Builder()
                    .url("${FlixProxyServer.DEC_API}/dec-flixcloud?type=token")
                    .post(tokenPayload.toRequestBody("application/json".toMediaTypeOrNull()))
                    .headers(decHeaders)
                    .build(),
            ).execute().use { it.parseAs<DecFlixCloudTokenResponseDto>(json) }

            if (tokenDto.status != 200 || tokenDto.result == null) return emptyList()

            val m3u8Body = client.newCall(
                GET("${FlixProxyServer.FLIX_CLOUD_URL}/api/m3u8/${tokenDto.result.token}", flixHeaders),
            ).execute().use { it.body.string() }

            val m3u8JsonElement = json.parseToJsonElement(m3u8Body)

            val streamPayload = buildJsonObject {
                putJsonObject("data") {
                    put("context", tokenDto.result.context)
                    put("stream_response", m3u8JsonElement.jsonObject)
                }
            }.toString()

            val streamDto = client.newCall(
                Request.Builder()
                    .url("${FlixProxyServer.DEC_API}/dec-flixcloud?type=stream")
                    .post(streamPayload.toRequestBody("application/json".toMediaTypeOrNull()))
                    .headers(decHeaders)
                    .build(),
            ).execute().use { it.parseAs<DecFlixCloudStreamResponseDto>(json) }

            if (streamDto.status != 200 || streamDto.result == null) return emptyList()

            val streamUrl = streamDto.result.stream
            val wPayload = streamDto.result.context["w_payload"]?.jsonPrimitive?.content ?: return emptyList()

            val localManifestUrl = server.createProxyUrl(streamUrl, wPayload)

            val videoList = mutableListOf<Video>()

            val audioLower = audio.lowercase()
            when {
                audioLower.contains("dual") -> {
                    val dubPrefix = if (showProvider) "[Dub] [$serverName] " else "[English Dub (Dual)] "
                    val subPrefix = if (showProvider) "[Sub] [$serverName] " else "[English Sub] "

                    videoList.addAll(
                        playlistUtils.extractFromHls(
                            playlistUrl = localManifestUrl,
                            referer = FlixProxyServer.FLIX_CLOUD_URL,
                            masterHeaders = headers,
                            videoHeaders = headers,
                            videoNameGen = { q -> dubPrefix + q },
                            subtitleList = subtitleTracks,
                        ),
                    )
                    videoList.addAll(
                        playlistUtils.extractFromHls(
                            playlistUrl = localManifestUrl,
                            referer = FlixProxyServer.FLIX_CLOUD_URL,
                            masterHeaders = headers,
                            videoHeaders = headers,
                            videoNameGen = { q -> subPrefix + q },
                            subtitleList = subtitleTracks,
                        ),
                    )
                }

                audioLower.contains("dub") -> {
                    val prefix = if (showProvider) "[Dub] [$serverName] " else "[English Dub] "
                    videoList.addAll(
                        playlistUtils.extractFromHls(
                            playlistUrl = localManifestUrl,
                            referer = FlixProxyServer.FLIX_CLOUD_URL,
                            masterHeaders = headers,
                            videoHeaders = headers,
                            videoNameGen = { q -> prefix + q },
                            subtitleList = subtitleTracks,
                        ),
                    )
                }

                audioLower.contains("hsub") -> {
                    val prefix = if (showProvider) "[HSub] [$serverName] " else "[English HSub] "
                    videoList.addAll(
                        playlistUtils.extractFromHls(
                            playlistUrl = localManifestUrl,
                            referer = FlixProxyServer.FLIX_CLOUD_URL,
                            masterHeaders = headers,
                            videoHeaders = headers,
                            videoNameGen = { q -> prefix + q },
                            subtitleList = subtitleTracks,
                        ),
                    )
                }

                else -> {
                    val prefix = if (showProvider) "[Sub] [$serverName] " else "[English Sub] "
                    videoList.addAll(
                        playlistUtils.extractFromHls(
                            playlistUrl = localManifestUrl,
                            referer = FlixProxyServer.FLIX_CLOUD_URL,
                            masterHeaders = headers,
                            videoHeaders = headers,
                            videoNameGen = { q -> prefix + q },
                            subtitleList = subtitleTracks,
                        ),
                    )
                }
            }

            val thumbnailVtt = embedDataDto.thumbnailsVtt?.takeIf { it.isNotBlank() }
            if (thumbnailVtt != null) {
                videoList.map { it.copy(internalData = "$THUMBNAILS_PREFIX$thumbnailVtt") }
            } else {
                videoList
            }
        }.getOrDefault(emptyList())
    }

    @Volatile
    private var imageTileHeaders = emptyMap<String, Headers>()

    @AnimiruOnly
    override suspend fun getVideoThumbnails(video: Video): ThumbnailInfo? {
        val vttUrl = video.internalData
            .takeIf { it.startsWith(THUMBNAILS_PREFIX) }
            ?.removePrefix(THUMBNAILS_PREFIX)
            ?.toHttpUrlOrNull()
            ?: return null
        val flixHeaders = headers.newBuilder()
            .set("Origin", FlixProxyServer.FLIX_CLOUD_URL)
            .set("Referer", "${FlixProxyServer.FLIX_CLOUD_URL}/")
            .build()
        val vttBody = client.get(vttUrl, flixHeaders).use { it.body.string() }
        val imageBase = vttUrl.newBuilder().addPathSegment("").build()
        val thumbnails = VideoThumbnails.fromVtt(vttBody, imageBase, flixHeaders) ?: return null
        imageTileHeaders = thumbnails.headers?.let { tileHeaders -> thumbnails.imageUrls.associateWith { tileHeaders } }.orEmpty()
        return ThumbnailInfo(
            tileInfo = thumbnails.tiles.map { TileInfo(it.imageIndex, it.timeMs, it.x, it.y, it.width, it.height) },
            imageTileUrls = thumbnails.imageUrls,
        )
    }

    @AnimiruOnly
    override suspend fun getImageTile(url: String): Bitmap? {
        val tileHeaders = imageTileHeaders[url] ?: headers
        return client.get(url, tileHeaders).use { BitmapFactory.decodeStream(it.body.byteStream()) }
    }

    private fun json5ToJson(input: String): String {
        val out = StringBuilder(input.length + 64)
        var i = 0
        val n = input.length
        var expectKeyOrClose = false

        while (i < n) {
            val c = input[i]
            when {
                c == '"' -> {
                    out.append(c)
                    i++
                    while (i < n) {
                        val sc = input[i]
                        out.append(sc)
                        i++
                        if (sc == '\\' && i < n) {
                            out.append(input[i])
                            i++
                        } else if (sc == '"') {
                            break
                        }
                    }
                    expectKeyOrClose = false
                }

                c == '\'' -> {
                    out.append('"')
                    i++
                    while (i < n) {
                        val sc = input[i]
                        if (sc == '\\' && i + 1 < n) {
                            val next = input[i + 1]
                            if (next == '\'') out.append('\'') else out.append(sc).append(next)
                            i += 2
                        } else if (sc == '\'') {
                            i++
                            break
                        } else if (sc == '"') {
                            out.append("\\\"")
                            i++
                        } else {
                            out.append(sc)
                            i++
                        }
                    }
                    out.append('"')
                    expectKeyOrClose = false
                }

                c == '{' || c == ',' -> {
                    out.append(c)
                    i++
                    expectKeyOrClose = true
                }

                c.isWhitespace() -> {
                    out.append(c)
                    i++
                }

                input.startsWith("void 0", i) &&
                    (i == 0 || !input[i - 1].isLetterOrDigit()) &&
                    (i + 6 >= n || !input[i + 6].isLetterOrDigit()) -> {
                    out.append("null")
                    i += 6
                    expectKeyOrClose = false
                }

                input.startsWith("undefined", i) &&
                    (i == 0 || !input[i - 1].isLetterOrDigit()) &&
                    (i + 9 >= n || !input[i + 9].isLetterOrDigit()) -> {
                    out.append("null")
                    i += 9
                    expectKeyOrClose = false
                }

                expectKeyOrClose && (c.isLetterOrDigit() || c == '_' || c == '$') -> {
                    val start = i
                    while (i < n && (input[i].isLetterOrDigit() || input[i] == '_' || input[i] == '$')) {
                        i++
                    }
                    val ident = input.substring(start, i)
                    var j = i
                    while (j < n && input[j].isWhitespace()) j++
                    if (j < n && input[j] == ':') {
                        out.append('"').append(ident).append('"')
                    } else {
                        out.append(ident)
                    }
                    expectKeyOrClose = false
                }

                else -> {
                    out.append(c)
                    i++
                    if (c == '}' || c == ']') expectKeyOrClose = false
                }
            }
        }
        return out.toString().replace(JSON5_TRAILING_COMMA_REGEX, "$1")
    }

    // ============================== VIDEO LIST (FALLBACK) ==============================

    override fun videoListRequest(episode: SEpisode): Request {
        val data = runCatching {
            episode.url.parseAs<EpisodeData>(json)
        }.getOrDefault(EpisodeData(slug = extractSlug(episode.url), season = 1, episode = 1))

        return GET("$API_BASE/api/stream?slug=${data.slug}&season=${data.season}&episode=${data.episode}", headers)
    }

    override fun videoListParse(response: Response): List<Video> {
        val slug = response.request.url.queryParameter("slug") ?: extractSlug(response.request.url.encodedPath)
        val season = response.request.url.queryParameter("season")?.toIntOrNull() ?: 1
        val episode = response.request.url.queryParameter("episode")?.toIntOrNull() ?: 1
        val cleanSlug = extractCleanSlug(slug)

        var streamData = runCatching {
            response.parseAs<StreamResponse>(json)
        }.getOrNull()

        if ((streamData == null || streamData.episodes.isEmpty()) && cleanSlug != slug) {
            val fallbackReq = GET("$API_BASE/api/stream?slug=$cleanSlug&season=$season&episode=$episode", headers)
            streamData = runCatching {
                val fallbackResp = client.newCall(fallbackReq).execute()
                fallbackResp.parseAs<StreamResponse>(json)
            }.getOrNull()
        }

        val hosters = streamData?.episodes?.flatMap { it.hosters }.orEmpty()

        val videos = hosters.parallelCatchingFlatMapBlocking { hosterItem ->
            extractVideoFromHoster(hosterItem, showProvider = true)
        }.toMutableList()

        videos.addAll(fetch3rdProviderVideos(slug, episode, showProvider = true))

        return videos.sortVideos()
    }

    private suspend fun extractVideoFromHoster(hosterItem: HosterItem, showProvider: Boolean = true): List<Video> {
        val rawHoster = hosterItem.hoster.orEmpty().trim().lowercase()
        val lang = hosterItem.language.orEmpty().lowercase()
        val uri = hosterItem.redirect_uri.orEmpty()
        if (uri.isBlank()) return emptyList()

        val typeTag = when {
            lang.contains("hsub") -> "[HSub]"
            lang.contains("dub") -> "[Dub]"
            else -> "[Sub]"
        }

        val langTag = when {
            lang.startsWith("eng") || lang == "en" -> "English"
            lang.startsWith("ger") || lang == "de" -> "German"
            lang.startsWith("jap") || lang == "ja" -> "Japanese"
            else -> lang.uppercase()
        }

        val hosterDisplayName = when (rawHoster) {
            "vidmoly" -> "Vidmoly"
            "voe" -> "VOE"
            "filemoon" -> "Filemoon"
            "doodstream", "dood" -> "DoodStream"
            "streamtape" -> "StreamTape"
            "luluvdo", "lulu" -> "LuluStream"
            "streamwish" -> "StreamWish"
            "vidguard" -> "Vidguard"
            "videzz" -> "Videzz"
            else -> rawHoster.replaceFirstChar { it.uppercase() }.ifBlank { "Stream" }
        }

        val prefix = if (showProvider) {
            "$typeTag [$hosterDisplayName] "
        } else {
            "[$langTag - ${typeTag.removeSurrounding("[", "]")}] "
        }

        return when {
            rawHoster == "vidmoly" || uri.contains("vidmoly") -> {
                vidMolyExtractor.videosFromUrl(uri, prefix = prefix)
            }

            rawHoster == "voe" || uri.contains("voe.") -> {
                voeExtractor.videosFromUrl(uri, prefix = prefix)
            }

            rawHoster == "filemoon" || uri.contains("filemoon") -> {
                filemoonExtractor.videosFromUrl(uri, prefix = prefix)
            }

            rawHoster == "doodstream" || rawHoster == "dood" || uri.contains("dood") || uri.contains("ds2play") || uri.contains("bysezejataos") -> {
                doodExtractor.videosFromUrl(uri, quality = "${prefix}DoodStream")
            }

            rawHoster == "streamtape" || uri.contains("streamtape") -> {
                streamTapeExtractor.videosFromUrl(uri, quality = "${prefix}StreamTape")
            }

            rawHoster == "luluvdo" || rawHoster == "lulu" || uri.contains("luluvdo") -> {
                luluExtractor.videosFromUrl(uri, prefix = prefix)
            }

            rawHoster == "streamwish" || uri.contains("streamwish") || uri.contains("wishembed") || uri.contains("swish") -> {
                streamWishExtractor.videosFromUrl(uri, prefix = prefix)
            }

            rawHoster == "vidguard" || uri.contains("vidguard") || uri.contains("vgfplay") || uri.contains("vembed") -> {
                vidGuardExtractor.videosFromUrl(uri, prefix = prefix)
            }

            rawHoster == "flixcloud" || rawHoster == "megacloud" || uri.contains("flixcloud") || uri.contains("megacloud") -> {
                val flixVids = extractFlixCloud(uri, hosterDisplayName, lang, showProvider)
                if (flixVids.isNotEmpty()) flixVids else universalExtractor.videosFromUrl(uri, headers, prefix = prefix)
            }

            uri.contains(".m3u8") -> {
                playlistUtils.extractFromHls(uri, videoNameGen = { q -> prefix + q })
            }

            else -> {
                universalExtractor.videosFromUrl(uri, headers, prefix = prefix)
            }
        }
    }

    // ============================== PREFERENCES & SORTING ==============================

    override fun List<Video>.sortVideos(): List<Video> {
        val preferredType = preferences.getString(PREF_TYPE_KEY, PREF_TYPE_DEFAULT).orEmpty().lowercase()
        val preferredHoster = preferences.getString(PREF_HOSTER_KEY, PREF_HOSTER_DEFAULT).orEmpty().lowercase()
        val preferredQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT).orEmpty()

        return sortedWith(
            compareByDescending<Video> { video ->
                val q = video.videoTitle.lowercase()
                when {
                    preferredType.isNotBlank() && q.contains("[$preferredType") -> 1
                    else -> 0
                }
            }.thenByDescending { video ->
                val q = video.videoTitle.lowercase()
                when {
                    preferredHoster.isNotBlank() && q.contains(preferredHoster) -> 1
                    else -> 0
                }
            }.thenByDescending { video ->
                when {
                    preferredQuality.isNotBlank() && video.videoTitle.contains(preferredQuality) -> 1
                    else -> 0
                }
            },
        )
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_LANG_KEY
            title = "Preferred Language Folder"
            entries = arrayOf("English", "German", "All Languages")
            entryValues = arrayOf("en", "de", "all")
            setDefaultValue(PREF_LANG_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_TYPE_KEY
            title = "Preferred Audio / Stream Type"
            entries = arrayOf("Dub (English / German Dub)", "Sub (Subbed)", "HSub (Hardsub)")
            entryValues = arrayOf("dub", "sub", "hsub")
            setDefaultValue(PREF_TYPE_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_HOSTER_KEY
            title = "Preferred Server / Hoster"
            entries = arrayOf("Fast Cloud", "VOE", "Vidmoly", "Filemoon", "DoodStream", "StreamTape", "LuluStream", "StreamWish", "Vidguard")
            entryValues = arrayOf("fast cloud", "voe", "vidmoly", "filemoon", "dood", "streamtape", "lulu", "streamwish", "vidguard")
            setDefaultValue(PREF_HOSTER_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred Quality"
            entries = arrayOf("1080p", "720p", "480p", "360p")
            entryValues = arrayOf("1080p", "720p", "480p", "360p")
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                val selected = newValue as String
                val index = findIndexOfValue(selected)
                val entry = entryValues[index] as String
                preferences.edit().putString(key, entry).commit()
            }
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_SHOW_THUMBNAILS_KEY
            title = "Show episode thumbnails"
            summary = "Display high quality episode thumbnail images in episode list"
            setDefaultValue(true)
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putBoolean(key, newValue as Boolean).commit()
            }
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_LOAD_DESCRIPTIONS_KEY
            title = "Load episode summaries (spoilers)"
            summary = "Fetch and show episode descriptions in the episode info"
            setDefaultValue(true)
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putBoolean(key, newValue as Boolean).commit()
            }
        }.also(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_LOAD_TITLES_KEY
            title = "Load episode titles"
            summary = "Fetch canonical episode titles from metadata service"
            setDefaultValue(true)
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putBoolean(key, newValue as Boolean).commit()
            }
        }.also(screen::addPreference)
    }

    // ============================== UTILITIES & DTOS ==============================

    private fun extractSlug(url: String): String = url.removePrefix("/anime/")
        .removePrefix("/")
        .substringBefore("?")
        .substringBefore("#")

    private fun extractCleanSlug(urlOrSlug: String): String {
        val slug = extractSlug(urlOrSlug)
        return slug.replace(Regex("-[a-z0-9]{6}$"), "")
    }

    private fun paginateList(list: List<SAnime>, page: Int, perPage: Int = 25): AnimesPage {
        val startIdx = (page - 1) * perPage
        val endIdx = minOf(startIdx + perPage, list.size)
        if (startIdx >= list.size) return AnimesPage(emptyList(), false)
        val sublist = list.subList(startIdx, endIdx)
        return AnimesPage(sublist, endIdx < list.size)
    }

    companion object {
        private const val API_BASE = "https://api.lunarx.cz"

        private const val PREF_LANG_KEY = "preferred_language"
        private const val PREF_LANG_DEFAULT = "en"

        private const val PREF_TYPE_KEY = "preferred_type"
        private const val PREF_TYPE_DEFAULT = "dub"

        private const val PREF_HOSTER_KEY = "preferred_hoster"
        private const val PREF_HOSTER_DEFAULT = "fast cloud"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"

        private const val PREF_SHOW_THUMBNAILS_KEY = "pref_show_thumbnails"
        private const val PREF_LOAD_DESCRIPTIONS_KEY = "pref_load_descriptions"
        private const val PREF_LOAD_TITLES_KEY = "pref_load_titles"
        private const val THUMBNAILS_PREFIX = "thumbnails:"

        private val EMBED_DATA_REGEX = Regex("""type:\s*"data",\s*data:\s*(\{.*?\}),?\s*uses:""", RegexOption.DOT_MATCHES_ALL)
        private val JSON5_TRAILING_COMMA_REGEX = Regex(""",\s*([}\]])""")
        private val HLS_SCRIPT_REGEX = Regex("""href="([^"]*hls\.js[^"]*)"""")
        private val XOR_MASK_REGEX = Regex("""for\(var f=\[(\d{1,3}(?:,\d{1,3}){15})]""")
    }

    @Serializable
    data class LatestResponse(
        val data: List<LatestAnimeItem> = emptyList(),
        val has_more: Boolean = false,
        val next_cursor: String? = null,
    )

    @Serializable
    data class LatestAnimeItem(
        val anime_id: String? = null,
        val title: String? = null,
        val cover: String? = null,
        val format: String? = null,
        val subbed: Int = 0,
        val dubbed: Int = 0,
        val episode_number: Int = 0,
        val episode_title: String? = null,
        val aired: String? = null,
    )

    @Serializable
    data class SearchResponse(
        val animes: List<AnimeItem> = emptyList(),
        val message: String? = null,
    )

    @Serializable
    data class AnimeItem(
        val slug: String? = null,
        val title: String? = null,
        val poster_url: String? = null,
        val description: String? = null,
        val genres: List<String> = emptyList(),
        val alt_titles: List<String> = emptyList(),
        val start_year: Int? = null,
        val end_year: Int? = null,
        val tmdb_id: String? = null,
    )

    @Serializable
    data class AnimeDetailResponse(
        val data: List<AnimeDetailItem> = emptyList(),
    )

    @Serializable
    data class AnimeDetailItem(
        val slug: String? = null,
        val title: String? = null,
        val poster_url: String? = null,
        val description: String? = null,
        val genres: List<String> = emptyList(),
        val alt_titles: List<String> = emptyList(),
        val start_year: Int? = null,
        val end_year: Int? = null,
        val movie: Boolean = false,
    )

    @Serializable
    data class SeasonsResponse(
        val seasons: Int = 1,
    )

    @Serializable
    data class EpisodesCountResponse(
        val episodes: Int = 0,
    )

    @Serializable
    data class StreamResponse(
        val episodes: List<StreamEpisodeItem> = emptyList(),
        val message: String? = null,
    )

    @Serializable
    data class StreamEpisodeItem(
        val episode: Int = 1,
        val season: Int = 1,
        val title: String? = null,
        val hosters: List<HosterItem> = emptyList(),
    )

    @Serializable
    data class HosterItem(
        val hoster: String? = null,
        val language: String? = null,
        val redirect_uri: String? = null,
        val owned: Boolean = false,
    )

    @Serializable
    data class EpisodeData(
        val slug: String? = null,
        val season: Int? = null,
        val episode: Int? = null,
        val globalEpisode: Int? = null,
    )

    @Serializable
    data class ThirdPartyResponse(
        val data: List<ThirdPartyItem> = emptyList(),
        val success: Boolean = false,
    )

    @Serializable
    data class ThirdPartyItem(
        val server: String? = null,
        val audio: String? = null,
        val player_url: String? = null,
    )

    @Serializable
    data class FlixcloudChapterDto(
        val start: Long? = null,
        val end: Long? = null,
    )

    @Serializable
    data class FlixcloudSubtitleDto(
        val url: String? = null,
        val language: String? = null,
    )

    @Serializable
    data class FlixcloudEmbedDataDto(
        val subtitles: List<FlixcloudSubtitleDto>? = null,
        @SerialName("thumbnails_vtt") val thumbnailsVtt: String? = null,
        @SerialName("intro_chapter") val introChapter: FlixcloudChapterDto? = null,
        @SerialName("outro_chapter") val outroChapter: FlixcloudChapterDto? = null,
    )

    @Serializable
    data class DecFlixCloudTokenResponseDto(
        val status: Int? = null,
        val result: DecFlixCloudTokenResultDto? = null,
    )

    @Serializable
    data class DecFlixCloudTokenResultDto(
        val token: String = "",
        val context: JsonObject = JsonObject(emptyMap()),
    )

    @Serializable
    data class DecFlixCloudStreamResponseDto(
        val status: Int? = null,
        val result: DecFlixCloudStreamResultDto? = null,
    )

    @Serializable
    data class DecFlixCloudStreamResultDto(
        val stream: String = "",
        val context: JsonObject = JsonObject(emptyMap()),
    )
}
