package eu.kanade.tachiyomi.animeextension.en.animotvslash

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.hlsdash.HlsDashServer
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.abyssextractor.AbyssExtractor
import eu.kanade.tachiyomi.lib.byseextractor.ByseExtractor
import eu.kanade.tachiyomi.lib.filemoonextractor.FilemoonExtractor
import eu.kanade.tachiyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.lib.streamwishextractor.StreamWishExtractor
import eu.kanade.tachiyomi.lib.universalextractor.UniversalExtractor
import eu.kanade.tachiyomi.lib.vidaraextractor.VidaraExtractor
import eu.kanade.tachiyomi.lib.vidhideextractor.VidHideExtractor
import eu.kanade.tachiyomi.lib.vidmolyextractor.VidMolyExtractor
import eu.kanade.tachiyomi.network.GET
import extensions.utils.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.delegate
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import org.jsoup.Jsoup
import uy.kohesive.injekt.injectLazy
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class Animotvslash :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true
    override val hasRelatedAnime = true

    // The host behind Animo answers 429 to bursts, and the player server rate limits too.
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(3) {
        it.host == baseUrl.toHttpUrl().host ||
            it.host == "animotvslash.ru" ||
            it.host == "player.animotv.ru" ||
            (it.host.endsWith(".animotvslash.ru") && it.host != "stream.animotvslash.ru")
    }

    // Some playlists answer 403 to the Range header the player always sends.
    override val streamInterceptors = listOf(
        object : StreamInterceptor {
            override fun handles(url: HttpUrl) = url.host == "stream.animotvslash.ru"

            override fun intercept(chain: Interceptor.Chain): Response {
                val request = chain.request()
                val response = chain.proceed(request)
                if (response.code != 403 || request.header("Range") == null) return response
                response.close()
                return chain.proceed(request.newBuilder().removeHeader("Range").build())
            }
        },
    )

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    // Preferences with property delegates
    private val preferredQuality by preferences.delegate(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)
    private val preferredAudio by preferences.delegate(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT)
    private val preferredServer by preferences.delegate(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)
    private val scorePosition by preferences.delegate(PREF_SCORE_POSITION_KEY, PREF_SCORE_POSITION_DEFAULT)
    private val showThumbnails by preferences.delegate(PREF_SHOW_THUMBNAILS_KEY, true)

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }
    private val streamWishExtractor by lazy { StreamWishExtractor(client, headers) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val byseExtractor by lazy { ByseExtractor(client, playlistUtils) }
    private val vidHideExtractor by lazy { VidHideExtractor(client, headers) }
    private val vidaraExtractor by lazy { VidaraExtractor(client) }
    private val vidMolyExtractor by lazy { VidMolyExtractor(client, headers) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val abyssExtractor by lazy { AbyssExtractor(client, headers) }
    private val animoJson by lazy { Json { ignoreUnknownKeys = true } }

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    // ============================== Popular ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        val url = if (page == 1) "$baseUrl/popular/" else "$baseUrl/popular/page/$page/"
        client.newCall(GET(url, headers)).execute().use(::parseAnimeListPage)
    }

    // ============================== Latest ==============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        val url = if (page == 1) "$baseUrl/latest-movies/" else "$baseUrl/latest-movies/page/$page/"
        client.newCall(GET(url, headers)).execute().use(::parseAnimeListPage)
    }

    // ============================== Search ==============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        val urlBuilder = if (query.isNotBlank()) {
            val searchBase = if (page == 1) "$baseUrl/" else "$baseUrl/page/$page/"
            searchBase.toHttpUrl().newBuilder()
                .addQueryParameter("s", query.trim())
        } else {
            val advBase = if (page == 1) "$baseUrl/advanced-search/" else "$baseUrl/advanced-search/page/$page/"
            advBase.toHttpUrl().newBuilder().apply {
                filters.forEach { filter ->
                    when (filter) {
                        is Filters.OrderFilter -> addQueryParameter("order", filter.toUriPart())

                        is Filters.TypeFilter -> {
                            if (!filter.isDefault()) addQueryParameter("type[]", filter.toUriPart())
                        }

                        is Filters.StatusFilter -> {
                            if (!filter.isDefault()) addQueryParameter("status[]", filter.toUriPart())
                        }

                        is Filters.QualityFilter -> {
                            if (!filter.isDefault()) addQueryParameter("quality[]", filter.toUriPart())
                        }

                        is Filters.YearFilter -> {
                            if (!filter.isDefault()) addQueryParameter("years[]", filter.toUriPart())
                        }

                        is Filters.CountryFilter -> {
                            if (!filter.isDefault()) addQueryParameter("country[]", filter.toUriPart())
                        }

                        is Filters.GenreFilter -> {
                            filter.selectedGenres().forEach { genre ->
                                addQueryParameter("genre[]", genre)
                            }
                        }

                        else -> {}
                    }
                }
            }
        }

        client.newCall(GET(urlBuilder.build(), headers)).execute().use(::parseAnimeListPage)
    }

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("Filters apply only when search is blank"),
        Filters.OrderFilter(),
        Filters.TypeFilter(),
        Filters.StatusFilter(),
        Filters.QualityFilter(),
        Filters.YearFilter(),
        Filters.CountryFilter(),
        Filters.GenreFilter(),
    )

    private fun parseAnimeListPage(response: Response): AnimesPage {
        if (response.code == 404) return AnimesPage(emptyList(), false)
        val doc = response.asJsoup()
        val animeList = doc.select("article.box, article.bs, div.bsx, div.animposx").mapNotNull { element ->
            val link = element.selectFirst("a.tip, a[itemprop=url], a") ?: return@mapNotNull null
            val titleStr = element.selectFirst("h2.entry-title, h2, .tt")?.text()?.trim()
                ?: link.attr("title").ifBlank { link.text().trim() }
            if (titleStr.isBlank()) return@mapNotNull null

            val href = link.attr("abs:href").ifBlank { link.attr("href") }
            val thumb = element.selectFirst("img")?.let { img ->
                img.attr("data-src").ifBlank { img.attr("abs:src") }.ifBlank { img.attr("src") }
            }

            SAnime.create().apply {
                title = titleStr
                setUrlWithoutDomain(href)
                thumbnail_url = thumb
            }
        }.distinctBy { it.url }

        val hasNext = doc.selectFirst(
            "div.pagination a.next, div.hpage a.next, div.hpage a.r, a.next.page-numbers",
        ) != null
        return AnimesPage(animeList, hasNext)
    }

    // ============================== Details & Episodes ==============================

    private fun normalizeSiteUrl(rawUrl: String): String {
        if (rawUrl.startsWith("http://") || rawUrl.startsWith("https://")) {
            val parsed = rawUrl.toHttpUrlOrNull() ?: return rawUrl
            val query = parsed.encodedQuery?.let { "?$it" }.orEmpty()
            return "$baseUrl${parsed.encodedPath}$query"
        }
        val path = if (rawUrl.startsWith("/")) rawUrl else "/$rawUrl"
        return "$baseUrl$path"
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = withContext(Dispatchers.IO) {
        val doc = client.newCall(GET(normalizeSiteUrl(anime.url), headers)).execute().use { it.asJsoup() }
        val animeThumb = doc.selectFirst("div.limage img, div.thumb img, div.poster img")?.let { img ->
            img.attr("data-src").ifBlank { img.attr("abs:src") }.ifBlank { img.attr("src") }
        } ?: anime.thumbnail_url

        val updatedAnime = if (fetchDetails) {
            val titleVal = doc.selectFirst("h1.entry-title")?.text()?.trim() ?: anime.title

            val genres = doc.select("ul.data li:has(b:contains(Genre)) a, div.genxed a, div.genres a")
                .joinToString { it.text().trim() }
            val networksOrDirectors = doc.select("ul.data li:has(b:contains(Network)) a")
                .joinToString { it.text().trim() }
                .ifBlank {
                    doc.select("ul.data li:has(b:contains(Director)) a")
                        .joinToString { it.text().trim() }
                }
                .ifBlank {
                    doc.select("span:contains(Studio) a").joinToString { it.text().trim() }
                }
            val statusText = doc.selectFirst("ul.data li:has(b:contains(Status)) span.colspan, span:contains(Status)")
                ?.text()?.trim().orEmpty()
            val releaseText = doc.selectFirst("ul.data li:has(b:contains(Release)) span.colspan")
                ?.text()?.trim().orEmpty()
            val durationText = doc.selectFirst("ul.data li:has(b:contains(Duration)) span.colspan")
                ?.text()?.trim().orEmpty()
            val countryText = doc.selectFirst("ul.data li:has(b:contains(Country)) span.colspan")
                ?.text()?.trim().orEmpty()

            val synopsis = doc.select("div.entry-content[itemprop=description] > p:not(.key), div.entry-content > p:not(.key)")
                .mapNotNull { it.text().trim().takeIf(String::isNotBlank) }
                .joinToString("\n\n")
                .ifBlank {
                    doc.selectFirst("div.ts-syn-body, div.desc")?.text()?.trim().orEmpty()
                }
            val scoreStr = doc.selectFirst("span[itemprop=ratingValue], div.rating strong, span.num")?.text()?.trim()
            val scoreVal = (scoreStr?.substringAfter(" ")?.toDoubleOrNull() ?: scoreStr?.toDoubleOrNull())
                ?.takeIf { it > 0.0 }

            SAnime.create().apply {
                url = anime.url
                title = titleVal
                thumbnail_url = animeThumb
                genre = genres.ifBlank { null }
                author = networksOrDirectors.ifBlank { null }
                status = when {
                    statusText.contains("Ongoing", ignoreCase = true) -> SAnime.ONGOING
                    statusText.contains("Completed", ignoreCase = true) -> SAnime.COMPLETED
                    else -> SAnime.UNKNOWN
                }
                description = buildDescription(
                    synopsis = synopsis,
                    score = scoreVal,
                    position = scorePosition,
                    statusText = statusText,
                    authorText = networksOrDirectors,
                    releaseText = releaseText,
                    durationText = durationText,
                    countryText = countryText,
                )
            }
        } else {
            null
        }

        val updatedEpisodes = if (fetchEpisodes) {
            val episodeElements = doc.select("div.epsdlist ul li, ul#ts-ep-list li, div.eplister ul li")
            if (episodeElements.isNotEmpty()) {
                episodeElements.mapNotNull { li ->
                    val link = li.selectFirst("a") ?: return@mapNotNull null
                    val epUrl = link.attr("abs:href").ifBlank { link.attr("href") }
                    if (epUrl.isBlank()) return@mapNotNull null

                    val eplNumRaw = li.selectFirst(".epl-num, .numep")?.text()?.trim().orEmpty()
                    val epTitle = li.selectFirst(".epl-title, .title")?.text()?.trim().orEmpty()
                    val dateStr = li.selectFirst(".epl-date, .date")?.text()?.trim()
                    val dateUpload = parseDate(dateStr)

                    val seasonMatch = SEASON_EP_REGEX.find(eplNumRaw)
                    val (season, epNum, nameFormatted, scanlatorText) = if (seasonMatch != null) {
                        val sNum = seasonMatch.groupValues[1].toIntOrNull() ?: 1
                        val eStr = seasonMatch.groupValues[2]
                        val eNum = eStr.toFloatOrNull() ?: 0f
                        val label = if (epTitle.isNotBlank() && !epTitle.equals("Episode $eStr", ignoreCase = true)) {
                            "S$sNum E$eStr - $epTitle"
                        } else {
                            "S$sNum E$eStr"
                        }
                        Quadruple(sNum, eNum, label, "Season $sNum")
                    } else {
                        val epNumStr = eplNumRaw.ifBlank {
                            link.text().substringAfter("Episode ").substringBefore(" ")
                        }
                        val eNum = epNumStr.toFloatOrNull() ?: 0.0f
                        val label = if (epTitle.isNotBlank() && !epTitle.equals("Episode $epNumStr", ignoreCase = true)) {
                            if (epTitle.startsWith("Episode ", ignoreCase = true)) epTitle else "Episode $epNumStr - $epTitle"
                        } else {
                            "Episode $epNumStr"
                        }
                        val subBadge = li.selectFirst(".sb, .sub, .typez")?.text()?.trim() ?: "Sub"
                        Quadruple(1, eNum, label, subBadge)
                    }

                    val ep = SEpisode.create().apply {
                        setUrlWithoutDomain(epUrl)
                        name = nameFormatted
                        episode_number = epNum
                        date_upload = dateUpload
                        scanlator = scanlatorText
                        if (showThumbnails) {
                            preview_url = animeThumb
                        }
                    }
                    ParsedEpisode(season, epNum, ep)
                }
                    .sortedWith(compareByDescending<ParsedEpisode> { it.season }.thenByDescending { it.epNum })
                    .map { it.episode }
            } else if (doc.selectFirst("div.player-embed iframe, div#pembed iframe, ul.mirror li a[data-em], select.mirror option[value]") != null) {
                val releaseDate = parseIsoDate(doc.selectFirst("ul.data time[itemprop=dateCreated]")?.text()?.trim())
                listOf(
                    SEpisode.create().apply {
                        url = anime.url
                        name = "Movie"
                        episode_number = 1.0f
                        date_upload = releaseDate
                        if (showThumbnails) {
                            preview_url = animeThumb
                        }
                    },
                )
            } else {
                emptyList()
            }
        } else {
            null
        }

        SAnimeUpdate(updatedAnime ?: anime, updatedEpisodes ?: episodes)
    }

    private data class ParsedEpisode(
        val season: Int,
        val epNum: Float,
        val episode: SEpisode,
    )

    private data class Quadruple<A, B, C, D>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
    )

    // ============================== Related ==============================

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> = withContext(Dispatchers.IO) {
        val related = client.newCall(GET(normalizeSiteUrl(anime.url), headers)).execute().use { response ->
            val doc = response.asJsoup()
            val currentPath = response.request.url.encodedPath.trimEnd('/')
            doc.select("div.latest.relat article.box, div.ts-related-sidebar ul.ts-related-list li, div#ts-rec-side ul.ts-related-list li")
                .mapNotNull { element ->
                    val link = element.selectFirst("a.tip, a") ?: return@mapNotNull null
                    val href = link.attr("abs:href").ifBlank { link.attr("href") }.ifBlank { return@mapNotNull null }
                    val titleStr = element.selectFirst("h2.entry-title, span.ts-rel-title")?.text()?.trim()
                        ?: link.attr("title").ifBlank { link.text().trim() }
                    if (titleStr.isBlank()) return@mapNotNull null

                    SAnime.create().apply {
                        title = titleStr
                        setUrlWithoutDomain(href)
                        thumbnail_url = element.selectFirst("img")?.let {
                            it.attr("data-src").ifBlank { it.attr("abs:src") }.ifBlank { it.attr("src") }
                        }
                    }
                }
                .filter { it.url.trimEnd('/') != currentPath }
                .distinctBy { it.url }
        }
        if (related.isEmpty()) emptyList() else listOf(Related("Related", related))
    }

    private fun buildDescription(
        synopsis: String?,
        score: Double?,
        position: String,
        statusText: String,
        authorText: String,
        releaseText: String,
        durationText: String,
        countryText: String,
    ): String = buildString {
        val scoreStars = score?.let {
            val full = (it / 2).toInt().coerceIn(0, 5)
            "★".repeat(full) + "☆".repeat(5 - full) + " ${"%.2f".format(it)}"
        }

        if (position == "top" && scoreStars != null) {
            append(scoreStars).append("\n\n")
        }

        if (!synopsis.isNullOrBlank()) {
            append(synopsis).append("\n\n")
        }

        if (statusText.isNotBlank()) append("Status: ").append(statusText).append("\n")
        if (releaseText.isNotBlank()) append("Release: ").append(releaseText).append("\n")
        if (durationText.isNotBlank()) append("Duration: ").append(durationText).append("\n")
        if (countryText.isNotBlank()) append("Country: ").append(countryText).append("\n")
        if (authorText.isNotBlank()) append("Network/Director: ").append(authorText).append("\n")

        if (position == "bottom" && scoreStars != null) {
            append("\n").append(scoreStars)
        }
    }.trim()

    private fun parseDate(dateStr: String?): Long {
        if (dateStr.isNullOrBlank()) return 0L
        return runCatching {
            DATE_FORMATTER.parse(dateStr)?.time ?: 0L
        }.getOrDefault(0L)
    }

    private fun parseIsoDate(dateStr: String?): Long {
        if (dateStr.isNullOrBlank()) return 0L
        return runCatching {
            ISO_DATE_FORMATTER.parse(dateStr)?.time ?: 0L
        }.getOrDefault(0L)
    }

    // ============================== Hoster & Videos ==============================

    @Serializable
    private data class HosterEmbed(
        val url: String = "",
        val audioType: String = "SUB",
    )

    @Serializable
    private data class AnimoPResponse(
        val master: String? = null,
        val alt: List<String> = emptyList(),
        val subs: List<AnimoPSub> = emptyList(),
    )

    @Serializable
    private data class AnimoPSub(
        val url: String? = null,
        val label: String? = null,
        val lang: String? = null,
    )

    @Serializable
    private data class AnimoPlayerSource(
        val src: String = "",
        val label: String? = null,
    )

    @Serializable
    private data class AnimoRuSourcesResponse(
        val sources: List<AnimoRuSource> = emptyList(),
    )

    @Serializable
    private data class AnimoRuSource(
        val id: String? = null,
        val name: String? = null,
        val kind: String? = null,
        val url: String? = null,
        val subtitles: List<AnimoRuSubtitle> = emptyList(),
    )

    @Serializable
    private data class AnimoRuSubtitle(
        val label: String? = null,
        val lang: String? = null,
        val url: String? = null,
    )

    @Serializable
    private data class VidoboxResponse(
        val stream: VidoboxStream? = null,
        val subtitles: List<VidoboxSubtitle> = emptyList(),
    )

    @Serializable
    private data class VidoboxStream(
        val url: String? = null,
        val type: String? = null,
        val sources: List<VidoboxSource> = emptyList(),
    )

    @Serializable
    private data class VidoboxSource(
        val url: String? = null,
        val type: String? = null,
        val quality: String? = null,
        val label: String? = null,
        val resolution: Int? = null,
        val alts: List<String> = emptyList(),
    )

    @Serializable
    private data class VidoboxSubtitle(
        val label: String? = null,
        val lang: String? = null,
        val src: String? = null,
        val default: Boolean = false,
    )

    @Serializable
    private data class P2PResolveResponse(
        val url: String? = null,
    )

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = withContext(Dispatchers.IO) {
        val doc = client.newCall(GET(normalizeSiteUrl(episode.url), headers)).execute().use { it.asJsoup() }

        val excludedServers = preferences.getStringSet(PREF_EXCLUDE_SERVERS_KEY, emptySet()) ?: emptySet()
        val excludedAudios = preferences.getStringSet(PREF_EXCLUDE_AUDIO_KEY, emptySet()) ?: emptySet()

        val serverEmbedsMap = linkedMapOf<String, MutableList<HosterEmbed>>()

        fun addEmbed(serverName: String, rawSrc: String, audioType: String) {
            val iframeSrc = when {
                rawSrc.startsWith("//") -> "https:$rawSrc"
                else -> rawSrc
            }.trim()
            if (iframeSrc.isBlank()) return
            if (serverName.equals("Trailer", ignoreCase = true) ||
                iframeSrc.contains("youtube.com", ignoreCase = true) ||
                iframeSrc.contains("youtu.be", ignoreCase = true)
            ) {
                return
            }
            if (serverName in excludedServers || audioType in excludedAudios) return
            val embeds = serverEmbedsMap.getOrPut(serverName) { mutableListOf() }
            if (embeds.none { it.url == iframeSrc && it.audioType == audioType }) {
                embeds.add(HosterEmbed(iframeSrc, audioType))
            }
        }

        // 1. Parse ul.mirror li a[data-em] (live .net markup)
        doc.select("ul.mirror li a[data-em]").forEach { anchor ->
            val label = anchor.text().trim()
            val base64Value = anchor.attr("data-em").trim()
            if (base64Value.isBlank()) return@forEach

            val decodedHtml = runCatching {
                String(Base64.decode(base64Value, Base64.DEFAULT))
            }.getOrNull() ?: return@forEach

            val iframeSrc = jsoupParseSrc(decodedHtml) ?: return@forEach
            val (serverName, audioType) = parseMirrorLabel(label)
            addEmbed(serverName, iframeSrc, audioType)
        }

        // 2. Check default iframe player (if not already present from ul.mirror)
        val mainIframeSrc = doc.selectFirst("div.player-embed iframe, div#pembed iframe")?.attr("src")
        if (!mainIframeSrc.isNullOrBlank()) {
            val normalizedMain = if (mainIframeSrc.startsWith("//")) "https:$mainIframeSrc" else mainIframeSrc
            val alreadyPresent = serverEmbedsMap.values.any { embeds -> embeds.any { it.url == normalizedMain } }
            if (!alreadyPresent) {
                val defaultName = when {
                    normalizedMain.contains("animotvslash.ru", ignoreCase = true) -> "AnimoTVSlash"
                    normalizedMain.contains("player.animotv.ru", ignoreCase = true) -> "ANIMO-P"
                    normalizedMain.contains("rumble", ignoreCase = true) -> "Rumble"
                    else -> "AnimoTVSlash"
                }
                addEmbed(defaultName, normalizedMain, "SUB")
            }
        }

        // 3. Parse legacy select.mirror option values (Base64 encoded HTML)
        doc.select("select.mirror option[value]").forEach { option ->
            val label = option.text().trim()
            val base64Value = option.attr("value").trim()
            if (base64Value.isBlank()) return@forEach

            val decodedHtml = runCatching {
                String(Base64.decode(base64Value, Base64.DEFAULT))
            }.getOrNull() ?: return@forEach

            val iframeSrc = jsoupParseSrc(decodedHtml) ?: return@forEach
            val (serverName, audioType) = parseMirrorLabel(label)
            addEmbed(serverName, iframeSrc, audioType)
        }

        val hosters = serverEmbedsMap.map { (serverName, embeds) ->
            Hoster(
                hosterName = serverName,
                hosterUrl = json.encodeToString(embeds),
            )
        }

        // Only the first few are loaded before the player opens, so opening an episode
        // does not burst the host with requests for every server at once.
        sortHostersByPreference(hosters).mapIndexed { index, hoster ->
            Hoster(
                hosterUrl = hoster.hosterUrl,
                hosterName = hoster.hosterName,
                videoList = hoster.videoList,
                internalData = hoster.internalData,
                lazy = index >= EAGER_HOSTERS,
            )
        }
    }

    private fun parseMirrorLabel(label: String): Pair<String, String> {
        val audioType = when {
            label.contains("SoftSub", ignoreCase = true) -> "SOFTSUB"
            label.contains("Dub", ignoreCase = true) -> "DUB"
            else -> "SUB"
        }
        val serverName = if (label.contains(" - ")) {
            label.substringAfter(" - ").trim().ifBlank { label }
        } else {
            label.ifBlank { "Server" }
        }
        return serverName to audioType
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val embeds = runCatching {
            animoJson.decodeFromString<List<HosterEmbed>>(hoster.hosterUrl)
        }.getOrElse {
            val parts = hoster.hosterUrl.split("|")
            val url = parts.getOrNull(0)
            if (url.isNullOrBlank()) return@withContext emptyList()
            val audio = parts.getOrNull(1) ?: "SUB"
            listOf(HosterEmbed(url, audio))
        }

        val videoList = mutableListOf<Video>()

        embeds.forEach { embed ->
            val embedUrl = embed.url
            val audioType = embed.audioType
            val serverLabel = hoster.hosterName

            runCatching {
                when {
                    // AnimoTVSlash SPA player (https://animotvslash.ru/watch/movie/<id> or /watch/tv/<id>/<season>/<ep>)
                    embedUrl.contains("animotvslash.ru/watch/", ignoreCase = true) -> {
                        videoList.addAll(
                            extractAnimoTvSlashRu(
                                embedUrl = embedUrl,
                                audioType = audioType,
                                serverLabel = serverLabel,
                            ),
                        )
                    }

                    // Vidobox direct JSON API (https://vidobox.us.cc/movie/<id> or /tv/<id>/<season>/<ep>)
                    embedUrl.contains("vidobox.us.cc", ignoreCase = true) -> {
                        videoList.addAll(
                            extractVidoboxVideos(
                                embedUrl = embedUrl,
                                audioType = audioType,
                                serverLabel = serverLabel,
                            ),
                        )
                    }

                    // VidFast (vidfast.pro -> vidfast.vc)
                    embedUrl.contains("vidfast", ignoreCase = true) -> {
                        val normalized = embedUrl.replace("vidfast.pro", "vidfast.vc", ignoreCase = true)
                        videoList.addAll(
                            extractWithUniversal(
                                embedUrl = normalized,
                                audioType = audioType,
                                serverLabel = serverLabel,
                            ),
                        )
                    }

                    // Modern JS embed servers (Vidnest, CineSrc, EmbedMaster, MultiEmbed, 2embed, Vidking)
                    embedUrl.contains("vidnest", ignoreCase = true) ||
                        embedUrl.contains("cinesrc", ignoreCase = true) ||
                        embedUrl.contains("embedmaster", ignoreCase = true) ||
                        embedUrl.contains("embdmstrplayer", ignoreCase = true) ||
                        embedUrl.contains("multiembed", ignoreCase = true) ||
                        embedUrl.contains("streamingnow.mov", ignoreCase = true) ||
                        embedUrl.contains("2embed", ignoreCase = true) ||
                        embedUrl.contains("vidking", ignoreCase = true) -> {
                        videoList.addAll(
                            extractWithUniversal(
                                embedUrl = embedUrl,
                                audioType = audioType,
                                serverLabel = serverLabel,
                            ),
                        )
                    }

                    // ANIMO-P (https://player.animotv.ru/e/<id> -> /v/<id>.json)
                    embedUrl.contains("player.animotv.ru/e/") -> {
                        val id = embedUrl.substringAfter("/e/").substringBefore("?").substringBefore("#").trimEnd('/')
                        val apiHeaders = headers.newBuilder().set("Referer", ANIMO_PLAYER).build()
                        val data = client.newCall(GET("${ANIMO_PLAYER}v/$id.json", apiHeaders))
                            .execute()
                            .use { it.parseAs<AnimoPResponse>(animoJson) }
                        val subtitles = data.subs.mapNotNull { sub ->
                            val subUrl = sub.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                            Track(subUrl, sub.label ?: sub.lang ?: "Subtitles")
                        }
                        val sources = (
                            listOfNotNull(data.master?.takeIf { it.isNotBlank() }) +
                                data.alt.filter { it.isNotBlank() }
                            )
                            .distinct()
                            .sortedBy { if (it.contains("rumble.com/hls-vod/") && !it.contains("studio-")) 1 else 0 }
                        for (mediaUrl in sources) {
                            val extracted = extractVideosFromSource(
                                mediaUrl = mediaUrl,
                                referer = ANIMO_PLAYER,
                                audioType = audioType,
                                serverLabel = serverLabel,
                                subtitles = subtitles,
                            )
                            if (extracted.isNotEmpty()) {
                                videoList.addAll(extracted)
                                break
                            }
                        }
                    }

                    // ANIMO-T, ANIMO-M, ANIMO-Mv2, ANIMO-H, ANIMO-D, ANIMO-O
                    embedUrl.contains("/jw-player/") ||
                        embedUrl.contains("/plyr-player/") ||
                        embedUrl.contains("/vidstack-player/") -> {
                        val pathTail = when {
                            embedUrl.contains("/vidstack-player/") -> embedUrl.substringAfter("/vidstack-player/").substringBefore("?").trimEnd('/')
                            embedUrl.contains("/plyr-player/") -> embedUrl.substringAfter("/plyr-player/").substringBefore("?").trimEnd('/')
                            else -> embedUrl.substringAfter("/jw-player/").substringBefore("?").trimEnd('/')
                        }
                        val legacyMediaUrl = if (!pathTail.startsWith("i-")) {
                            runCatching {
                                val jsonStr = String(Base64.decode(pathTail, Base64.DEFAULT or Base64.NO_WRAP))
                                jsonStr.substringAfter("\"url\":\"").substringBefore("\"").replace("\\/", "/")
                            }.getOrNull()
                        } else {
                            null
                        }

                        val sourceUrls = if (!legacyMediaUrl.isNullOrBlank() &&
                            (legacyMediaUrl.contains(".m3u8") || legacyMediaUrl.contains(".mp4"))
                        ) {
                            listOf(legacyMediaUrl)
                        } else {
                            playerSourceUrls(
                                client.newCall(GET(embedUrl, headers)).execute().use { it.body.string() },
                            )
                        }

                        for (sourceUrl in sourceUrls) {
                            val extracted = extractVideosFromSource(
                                mediaUrl = sourceUrl,
                                referer = ANIMO_PLAYER,
                                audioType = audioType,
                                serverLabel = serverLabel,
                            )
                            if (extracted.isNotEmpty()) {
                                videoList.addAll(extracted)
                                break
                            }
                        }
                    }

                    // Moon (bysezoxexe / filemoon)
                    embedUrl.contains("bysezoxexe") || embedUrl.contains("byse") -> {
                        val extracted = byseExtractor.videosFromUrl(embedUrl, "$audioType - Moon: ", headers)
                        if (extracted.isNotEmpty()) {
                            videoList.addAll(extracted)
                        } else {
                            val fmExtracted = filemoonExtractor.videosFromUrl(embedUrl, "$audioType - Moon:")
                            if (fmExtracted.isNotEmpty()) {
                                videoList.addAll(fmExtracted)
                            } else {
                                videoList.addAll(
                                    streamWishExtractor.videosFromUrl(embedUrl) { quality -> "$audioType - Moon:$quality" },
                                )
                            }
                        }
                    }

                    embedUrl.contains("filemoon") -> {
                        videoList.addAll(filemoonExtractor.videosFromUrl(embedUrl, "$audioType - Moon:"))
                    }

                    // Wish (streamwish / hgcloud.to)
                    embedUrl.contains("streamwish") || embedUrl.contains("hgcloud") -> {
                        videoList.addAll(
                            streamWishExtractor.videosFromUrl(embedUrl) { quality -> "$audioType - Wish:$quality" },
                        )
                    }

                    // VIDH (vidhide / minochinos / morencius)
                    embedUrl.contains("vidhide") || embedUrl.contains("minochinos") || embedUrl.contains("morencius") -> {
                        videoList.addAll(
                            vidHideExtractor.videosFromUrl(embedUrl) { quality -> "$audioType - VidHide:$quality" },
                        )
                    }

                    // VIDA (vidara)
                    embedUrl.contains("vidara") -> {
                        videoList.addAll(
                            vidaraExtractor.videosFromUrl(embedUrl, "$audioType - "),
                        )
                    }

                    // Moly (vidmoly.live / vidmoly.org / etc.)
                    embedUrl.contains("vidmoly") -> {
                        videoList.addAll(
                            vidMolyExtractor.videosFromUrl(embedUrl, "$audioType - Moly: "),
                        )
                    }

                    // MP4 (mp4upload)
                    embedUrl.contains("mp4upload") -> {
                        videoList.addAll(
                            mp4uploadExtractor.videosFromUrl(embedUrl, headers, prefix = "$audioType - MP4: "),
                        )
                    }

                    // Hydrax (abyssplayer / abyss)
                    embedUrl.contains("abyss") || embedUrl.contains("hydrax") -> {
                        videoList.addAll(
                            abyssExtractor.videosFromUrl(embedUrl, "$baseUrl/").map { video ->
                                video.copy(videoTitle = "$audioType - ${video.videoTitle}")
                            },
                        )
                    }

                    embedUrl.contains("p2pplay") -> {
                        val file1 = embedUrl.substringAfter("#", "").trim()
                        val parsedEmbed = embedUrl.toHttpUrlOrNull()
                        val resolvedTarget = if (file1.isNotBlank() && parsedEmbed != null) {
                            val origin = "${parsedEmbed.scheme}://${parsedEmbed.host}"
                            val resolveUrl = "$origin/api/public/resolve".toHttpUrl().newBuilder()
                                .addQueryParameter("file1", file1)
                                .addQueryParameter("host", parsedEmbed.host)
                                .build()
                            val resolveHeaders = headers.newBuilder()
                                .set("Referer", "$origin/")
                                .set("X-Forwarded-Host", parsedEmbed.host)
                                .build()
                            runCatching {
                                network.client.newCall(GET(resolveUrl, resolveHeaders)).execute().use { resp ->
                                    if (!resp.isSuccessful) return@use null
                                    resp.parseAs<P2PResolveResponse>(animoJson).url?.takeIf { it.isNotBlank() }
                                }
                            }.getOrNull()
                        } else {
                            null
                        }

                        val targetUrl = resolvedTarget ?: embedUrl
                        val html = network.client.newCall(GET(targetUrl, headers)).execute().use { resp ->
                            if (!resp.isSuccessful) return@use ""
                            resp.body.string().replace("\\/", "/")
                        }
                        val m3u8Url = MEDIA_M3U8_REGEX.find(html)?.groupValues?.get(1)
                        if (!m3u8Url.isNullOrBlank()) {
                            videoList.addAll(
                                playlistUtils.extractFromHls(
                                    playlistUrl = m3u8Url,
                                    referer = targetUrl,
                                    videoNameGen = { quality -> "$audioType - $serverLabel: $quality" },
                                ),
                            )
                        } else {
                            videoList.addAll(
                                extractWithUniversal(targetUrl, audioType, serverLabel),
                            )
                        }
                    }

                    else -> {
                        val html = network.client.newCall(GET(embedUrl, headers)).execute().use { resp ->
                            if (!resp.isSuccessful) return@use ""
                            resp.body.string().replace("\\/", "/")
                        }
                        val m3u8Url = MEDIA_M3U8_REGEX.find(html)?.groupValues?.get(1)
                        if (!m3u8Url.isNullOrBlank()) {
                            videoList.addAll(
                                playlistUtils.extractFromHls(
                                    playlistUrl = m3u8Url,
                                    referer = embedUrl,
                                    videoNameGen = { quality -> "$audioType - $serverLabel: $quality" },
                                ),
                            )
                        } else {
                            videoList.addAll(
                                extractWithUniversal(embedUrl, audioType, serverLabel),
                            )
                        }
                    }
                }
            }
        }

        videoList.sortVideos()
    }

    private fun extractAnimoTvSlashRu(
        embedUrl: String,
        audioType: String,
        serverLabel: String,
    ): List<Video> {
        val parsed = embedUrl.toHttpUrlOrNull() ?: return emptyList()
        val segments = parsed.pathSegments.filter { it.isNotBlank() }
        // /watch/movie/<id> or /watch/tv/<id>/<season>/<episode>
        val watchIdx = segments.indexOf("watch")
        if (watchIdx < 0 || watchIdx + 2 >= segments.size) return emptyList()
        val kind = segments[watchIdx + 1]
        val id = segments[watchIdx + 2]

        val apiUrl = when (kind) {
            "movie" -> "$ANIMO_RU_ORIGIN/api/titles/movie/$id/sources"

            "tv" -> {
                val season = segments.getOrNull(watchIdx + 3) ?: "1"
                val ep = segments.getOrNull(watchIdx + 4) ?: "1"
                "$ANIMO_RU_ORIGIN/api/titles/tv/$id/sources?season=$season&episode=$ep"
            }

            else -> return emptyList()
        }

        val apiHeaders = headers.newBuilder()
            .set("Referer", "$ANIMO_RU_ORIGIN/")
            .set("Origin", ANIMO_RU_ORIGIN)
            .set("Accept", "application/json")
            .build()

        val sourcesResp = network.client.newCall(GET(apiUrl, apiHeaders)).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.parseAs<AnimoRuSourcesResponse>(animoJson)
        }

        val validSources = sourcesResp.sources.filter { src ->
            val u = src.url.orEmpty()
            u.isNotBlank() && !u.contains("YOUR-CDN.example", ignoreCase = true)
        }
        if (validSources.isEmpty()) return emptyList()

        // Prefer direct HTTP sources (hls/mp4/vidobox) before WebView-based embeds.
        val ordered = validSources.sortedBy { src ->
            val u = src.url.orEmpty()
            when {
                src.kind == "hls" || src.kind == "mp4" -> 0
                u.contains("vidobox.us.cc", ignoreCase = true) -> 1
                u.contains("vidfast", ignoreCase = true) -> 2
                u.contains("vidnest", ignoreCase = true) -> 3
                u.contains("embedmaster", ignoreCase = true) -> 4
                else -> 5
            }
        }

        for (src in ordered) {
            val rawUrl = src.url?.replace("&amp;", "&").orEmpty()
            val subtitles = src.subtitles.mapNotNull { sub ->
                val subUrl = sub.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                Track(subUrl, sub.label ?: sub.lang ?: "Subtitles")
            }

            val videos = when {
                src.kind == "hls" || rawUrl.contains(".m3u8", ignoreCase = true) -> {
                    extractVideosFromSource(
                        mediaUrl = rawUrl,
                        referer = "$ANIMO_RU_ORIGIN/",
                        audioType = audioType,
                        serverLabel = serverLabel,
                        subtitles = subtitles,
                    )
                }

                src.kind == "mp4" || rawUrl.contains(".mp4", ignoreCase = true) -> {
                    extractVideosFromSource(
                        mediaUrl = rawUrl,
                        referer = "$ANIMO_RU_ORIGIN/",
                        audioType = audioType,
                        serverLabel = serverLabel,
                        subtitles = subtitles,
                    )
                }

                rawUrl.contains("vidobox.us.cc", ignoreCase = true) -> {
                    extractVidoboxVideos(
                        embedUrl = rawUrl,
                        audioType = audioType,
                        serverLabel = serverLabel,
                        extraSubtitles = subtitles,
                    )
                }

                else -> {
                    val normalized = if (rawUrl.contains("vidfast.pro", ignoreCase = true)) {
                        rawUrl.replace("vidfast.pro", "vidfast.vc", ignoreCase = true)
                    } else {
                        rawUrl
                    }
                    extractWithUniversal(
                        embedUrl = normalized,
                        audioType = audioType,
                        serverLabel = serverLabel,
                        extraSubtitles = subtitles,
                    )
                }
            }

            if (videos.isNotEmpty()) return videos
        }

        return emptyList()
    }

    private fun extractVidoboxVideos(
        embedUrl: String,
        audioType: String,
        serverLabel: String,
        extraSubtitles: List<Track> = emptyList(),
    ): List<Video> {
        val parsed = embedUrl.toHttpUrlOrNull() ?: return emptyList()
        val path = parsed.encodedPath.trimStart('/')
        if (path.isBlank()) return emptyList()

        val vidoboxHeaders = headers.newBuilder()
            .set("Referer", "$VIDOBOX_ORIGIN/")
            .set("Origin", VIDOBOX_ORIGIN)
            .set("Accept", "application/json")
            .build()

        for (serverParam in listOf(null, "kekka", "baka", "beta")) {
            val apiUrl = if (serverParam == null) {
                "$VIDOBOX_ORIGIN/api/$path"
            } else {
                "$VIDOBOX_ORIGIN/api/$path?server=$serverParam"
            }

            val data = runCatching {
                network.client.newCall(GET(apiUrl, vidoboxHeaders)).execute().use { resp ->
                    if (!resp.isSuccessful) return@use null
                    resp.parseAs<VidoboxResponse>(animoJson)
                }
            }.getOrNull() ?: continue

            val subtitles = (
                data.subtitles
                    .sortedByDescending { it.default }
                    .mapNotNull { sub ->
                        val src = sub.src?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                        val fullUrl = if (src.startsWith("/")) "$VIDOBOX_ORIGIN$src" else src
                        Track(fullUrl, sub.label ?: sub.lang ?: "Subtitles")
                    } + extraSubtitles
                ).distinctBy { it.url }

            val stream = data.stream ?: continue
            val streamHeaders = headers.newBuilder()
                .set("Referer", "$VIDOBOX_ORIGIN/")
                .set("Accept", "*/*")
                .build()

            val videos = mutableListOf<Video>()
            val sourceItems = stream.sources.ifEmpty {
                listOfNotNull(
                    stream.url?.takeIf { it.isNotBlank() }?.let {
                        VidoboxSource(url = it, type = stream.type, label = "Auto")
                    },
                )
            }

            for (source in sourceItems) {
                val sourceUrl = source.url?.takeIf { it.isNotBlank() } ?: continue
                val isHls = source.type.equals("hls", ignoreCase = true) ||
                    stream.type.equals("hls", ignoreCase = true) ||
                    sourceUrl.contains(".m3u8", ignoreCase = true)
                val qLabel = source.label?.takeIf { it.isNotBlank() }
                    ?: source.quality?.takeIf { it.isNotBlank() }
                    ?: source.resolution?.let { "${it}p" }
                    ?: "Auto"

                if (isHls) {
                    val extracted = runCatching {
                        playlistUtils.extractFromHls(
                            playlistUrl = sourceUrl,
                            referer = "$VIDOBOX_ORIGIN/",
                            masterHeaders = streamHeaders,
                            videoHeaders = streamHeaders,
                            subtitleList = subtitles,
                            videoNameGen = { quality -> "$audioType - $serverLabel: $quality" },
                        )
                    }.getOrDefault(emptyList())
                    if (extracted.isNotEmpty()) {
                        videos.addAll(extracted)
                    }
                } else {
                    val res = source.resolution
                        ?: Regex("""(\d{3,4})p""").find(qLabel)?.groupValues?.get(1)?.toIntOrNull()
                    videos.add(
                        Video(
                            videoUrl = sourceUrl,
                            videoTitle = "$audioType - $serverLabel: $qLabel",
                            resolution = res,
                            headers = streamHeaders,
                            subtitleTracks = subtitles,
                        ),
                    )
                }
            }

            if (videos.isNotEmpty()) return videos
        }

        return emptyList()
    }

    private fun extractWithUniversal(
        embedUrl: String,
        audioType: String,
        serverLabel: String,
        extraSubtitles: List<Track> = emptyList(),
    ): List<Video> {
        val embedHost = embedUrl.toHttpUrlOrNull()?.host
        val embedHeaders = headers.newBuilder()
            .set("Referer", "$baseUrl/")
            .set("Origin", baseUrl)
            .build()
        val videoHeaders = if (!embedHost.isNullOrBlank()) {
            headers.newBuilder()
                .set("Referer", "https://$embedHost/")
                .set("Origin", "https://$embedHost")
                .build()
        } else {
            embedHeaders
        }

        val extracted = runCatching {
            universalExtractor.videosFromUrl(embedUrl, embedHeaders, prefix = "$audioType - $serverLabel")
        }.getOrDefault(emptyList())

        return extracted.map { video ->
            val mergedSubs = (video.subtitleTracks + extraSubtitles).distinctBy { it.url }
            Video(
                videoUrl = video.videoUrl,
                videoTitle = video.videoTitle,
                resolution = video.resolution,
                headers = videoHeaders,
                audioTracks = video.audioTracks,
                subtitleTracks = mergedSubs,
            )
        }
    }

    private fun buildStreamHeaders(mediaUrl: String, referer: String) = headers.newBuilder().apply {
        set("Accept", "*/*")
        when {
            mediaUrl.contains("rumble.com") && !mediaUrl.contains("studio-") -> {
                set("User-Agent", ANDROID_USER_AGENT)
                set("Referer", "https://rumble.com/")
                removeAll("Origin")
            }

            referer.isNotBlank() -> {
                set("Referer", referer)
                set("Origin", "https://${referer.toHttpUrl().host}")
            }
        }
    }.build()

    private fun extractHlsVideos(
        playlistUrl: String,
        referer: String,
        subtitleList: List<Track> = emptyList(),
        videoNameGen: (String) -> String,
    ): List<Video> {
        val streamHeaders = buildStreamHeaders(playlistUrl, referer)
        val isPlayableM3u8 = runCatching {
            network.client.newCall(GET(playlistUrl, streamHeaders)).execute().use { response ->
                response.isSuccessful && response.body.string().contains("#EXTM3U")
            }
        }.getOrDefault(false)

        if (!isPlayableM3u8) return emptyList()

        val videos = runCatching {
            playlistUtils.extractFromHls(
                playlistUrl = playlistUrl,
                referer = if (playlistUrl.contains("rumble.com") && !playlistUrl.contains("studio-")) "https://rumble.com/" else referer,
                masterHeaders = streamHeaders,
                videoHeaders = streamHeaders,
                subtitleList = subtitleList,
                videoNameGen = videoNameGen,
            )
        }.getOrNull() ?: return emptyList()

        // The variants are alike, so the first one that answers tells whether they play.
        var isFmp4 = false
        val firstPlayable = videos.indexOfFirst { video ->
            runCatching {
                network.client.newCall(GET(video.videoUrl, streamHeaders)).execute().use { response ->
                    if (!response.isSuccessful) return@use false
                    val playlist = response.body.string()
                    val playable = playlist.contains("#EXTM3U")
                    if (playable) isFmp4 = playlist.contains("#EXT-X-MAP:")
                    playable
                }
            }.getOrDefault(false)
        }
        if (firstPlayable < 0) return emptyList()
        val playableVideos = videos.drop(firstPlayable)

        // The app's FFmpeg cannot resume fMP4 HLS after a seek, so play it as DASH.
        // This build of hlsdash handles one separate audio rendition; leave combined/multi-audio as HLS.
        val audioTracks = playableVideos.first().audioTracks
        return if (isFmp4 && audioTracks.size == 1) {
            playableVideos.map { video ->
                video.copy(
                    videoUrl = HlsDashServer.register(client, streamHeaders, video.videoUrl, audioTracks.single().url),
                    audioTracks = emptyList(),
                )
            }
        } else {
            playableVideos
        }
    }

    private fun extractVideosFromSource(
        mediaUrl: String,
        referer: String,
        audioType: String,
        serverLabel: String,
        subtitles: List<Track> = emptyList(),
    ): List<Video> = when {
        mediaUrl.contains(".m3u8") -> extractHlsVideos(
            playlistUrl = mediaUrl,
            referer = referer,
            subtitleList = subtitles,
            videoNameGen = { quality -> "$audioType - $serverLabel: $quality" },
        )

        mediaUrl.contains(".mp4") -> listOf(
            Video(
                videoUrl = mediaUrl,
                videoTitle = "$audioType - $serverLabel",
                headers = buildStreamHeaders(mediaUrl, referer),
                subtitleTracks = subtitles,
            ),
        )

        else -> emptyList()
    }

    /** The site players keep their sources in a `sources` array or a single `src` setting. */
    private fun playerSourceUrls(html: String): List<String> {
        val page = html.replace("\\/", "/")

        val fromArray = PLAYER_SOURCES_REGEX.find(page)?.groupValues?.get(1)
            ?.let { runCatching { animoJson.decodeFromString<List<AnimoPlayerSource>>(it) }.getOrNull() }
            ?.mapNotNull { it.src.takeIf(String::isNotBlank) }
            .orEmpty()
        if (fromArray.isNotEmpty()) return fromArray.distinct()

        val cfgSrc = Regex("""\bsrc\s*:\s*("(?:[^"\\]|\\.)*")""").find(page)
            ?.groupValues?.get(1)
            ?.removeSurrounding("\"")
            ?.replace("\\/", "/")
            ?.takeIf { it.startsWith("http") }
        if (cfgSrc != null) return listOf(cfgSrc)

        return listOfNotNull(
            MEDIA_M3U8_REGEX.find(page)?.groupValues?.get(1),
            MEDIA_MP4_REGEX.find(page)?.groupValues?.get(1),
        ).distinct()
    }

    private fun jsoupParseSrc(html: String): String? {
        val doc = Jsoup.parse(html)
        return doc.selectFirst("iframe")?.attr("src")
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferredQuality
        val audio = preferredAudio

        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(audio, ignoreCase = true) }
                .thenByDescending { it.videoTitle.contains(quality, ignoreCase = true) }
                .thenByDescending { it.resolution ?: 0 },
        )
    }

    private fun sortHostersByPreference(hosters: List<Hoster>): List<Hoster> {
        val server = preferredServer
        if (server == "auto") return hosters

        return hosters.sortedByDescending {
            it.hosterName.contains(server, ignoreCase = true)
        }
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = PREF_SERVER_DEFAULT,
            title = "Preferred Server",
            summary = "%s",
            entries = SERVER_ENTRIES,
            entryValues = SERVER_VALUES,
        )

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = PREF_QUALITY_DEFAULT,
            title = "Preferred Quality",
            summary = "%s",
            entries = listOf("2160p", "1080p", "720p", "480p", "360p"),
            entryValues = listOf("2160p", "1080p", "720p", "480p", "360p"),
        )

        screen.addListPreference(
            key = PREF_AUDIO_KEY,
            default = PREF_AUDIO_DEFAULT,
            title = "Preferred Audio/Subtitle Type",
            summary = "%s",
            entries = listOf("Subbed", "SoftSub", "Dubbed"),
            entryValues = listOf("SUB", "SOFTSUB", "DUB"),
        )

        screen.addListPreference(
            key = PREF_SCORE_POSITION_KEY,
            default = PREF_SCORE_POSITION_DEFAULT,
            title = "Score Display Position",
            summary = "%s",
            entries = listOf("Top of description", "Bottom of description", "Disabled"),
            entryValues = listOf("top", "bottom", "disabled"),
        )

        screen.addSwitchPreference(
            key = PREF_SHOW_THUMBNAILS_KEY,
            default = true,
            title = "Show episode thumbnails",
            summary = "Display preview thumbnails in episode list",
        )

        screen.addSetPreference(
            key = PREF_EXCLUDE_SERVERS_KEY,
            default = emptySet(),
            title = "Exclude Servers",
            summary = "Select servers to hide from stream options",
            entries = SERVER_ENTRIES.drop(1),
            entryValues = SERVER_VALUES.drop(1),
        )

        screen.addSetPreference(
            key = PREF_EXCLUDE_AUDIO_KEY,
            default = emptySet(),
            title = "Exclude Audio Format",
            summary = "Select audio formats to hide from stream options",
            entries = listOf("Subbed", "SoftSub", "Dubbed"),
            entryValues = listOf("SUB", "SOFTSUB", "DUB"),
        )
    }

    companion object {
        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "auto"

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"

        private const val PREF_AUDIO_KEY = "pref_audio"
        private const val PREF_AUDIO_DEFAULT = "SUB"

        private const val PREF_SCORE_POSITION_KEY = "pref_score_position"
        private const val PREF_SCORE_POSITION_DEFAULT = "top"

        private const val PREF_SHOW_THUMBNAILS_KEY = "pref_show_thumbnails"

        private const val PREF_EXCLUDE_SERVERS_KEY = "pref_exclude_servers"
        private const val PREF_EXCLUDE_AUDIO_KEY = "pref_exclude_audio"

        private val SERVER_ENTRIES = listOf(
            "Auto", "AnimoTVSlash", "Vidnest", "VidFast", "EmbedMaster", "MultiEmbed", "2embed", "Vidking", "HD",
            "ANIMO-P", "ANIMO-T", "ANIMO-M", "ANIMO-Mv2", "ANIMO-H", "ANIMO-D", "ANIMO-O",
            "Moon (Byse/Filemoon)", "Wish (StreamWish)", "VIDH (VidHide)", "VIDA (Vidara)",
            "Moly (VidMoly)", "MP4 (Mp4upload)", "Hydrax (Abyss)", "HD0", "Rumble", "P2PPlay",
        )
        private val SERVER_VALUES = listOf(
            "auto", "AnimoTVSlash", "Vidnest", "VidFast", "EmbedMaster", "MultiEmbed", "2embed", "Vidking", "HD",
            "ANIMO-P", "ANIMO-T", "ANIMO-M", "ANIMO-Mv2", "ANIMO-H", "ANIMO-D", "ANIMO-O",
            "Moon", "Wish", "VIDH", "VIDA",
            "Moly", "MP4", "Hydrax", "HD0", "Rumble", "P2PPlay",
        )

        private const val ANIMO_PLAYER = "https://player.animotv.ru/"
        private const val ANIMO_RU_ORIGIN = "https://animotvslash.ru"
        private const val VIDOBOX_ORIGIN = "https://vidobox.us.cc"
        private const val EAGER_HOSTERS = 4

        private val SEASON_EP_REGEX = Regex("""S(\d+)\s*EP\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)
        private val MEDIA_M3U8_REGEX = Regex("""["']?(https?://[^"'\s]+\.m3u8[^"'\s]*)["']?""")
        private val MEDIA_MP4_REGEX = Regex("""["']?(https?://[^"'\s]+\.mp4[^"'\s]*)["']?""")
        private val PLAYER_SOURCES_REGEX = Regex("""\bsources\s*:\s*(\[\{"src".*?\}\])""")

        private const val ANDROID_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        private val DATE_FORMATTER = SimpleDateFormat("MMMM d, yyyy", Locale.ENGLISH)
        private val ISO_DATE_FORMATTER = SimpleDateFormat("yyyy-MM-dd", Locale.ENGLISH)
    }
}
