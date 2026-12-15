package eu.kanade.tachiyomi.animeextension.en.gogoanime

import android.util.Base64
import androidx.preference.PreferenceScreen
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
import eu.kanade.tachiyomi.lib.byseextractor.ByseExtractor
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.lib.universalextractor.UniversalExtractor
import eu.kanade.tachiyomi.lib.vidmolyextractor.VidMolyExtractor
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.interceptor.rateLimit
import extensions.utils.UrlUtils
import extensions.utils.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Response
import org.jsoup.nodes.Document
import uy.kohesive.injekt.injectLazy
import java.text.SimpleDateFormat
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Gogoanime :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder =
        rateLimit(permits = 4, period = 1.seconds)

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    // Shared Video Extractors
    private val playlistUtils by lazy { PlaylistUtils(client) }
    private val vidmolyExtractor by lazy {
        VidMolyExtractor(client, headers)
    }
    private val byseExtractor by lazy { ByseExtractor(client, playlistUtils) }
    private val universalExtractor by lazy { UniversalExtractor(client) }
    private val megaPlayProxy by lazy { MegaPlayProxy(client) }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(GET("$baseUrl/anime/?order=popular&page=$page", headers)).execute().use {
            parseAnimeListPage(it)
        }
    }

    // ============================== Latest ================================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(GET("$baseUrl/anime/?order=latest&page=$page", headers)).execute().use {
            parseAnimeListPage(it)
        }
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        val url = if (query.isNotBlank()) {
            val encodedQuery = java.net.URLEncoder.encode(query, "UTF-8")
            if (page == 1) "$baseUrl/?s=$encodedQuery" else "$baseUrl/page/$page/?s=$encodedQuery"
        } else {
            buildFilteredUrl(page, filters)
        }
        client.newCall(GET(url, headers)).execute().use { parseAnimeListPage(it) }
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Text search ignores filter selections"),
        AnimeFilter.Separator(),
        Filters.OrderByFilter(),
        Filters.StatusFilter(),
        Filters.TypeFilter(),
        Filters.SubFilter(),
        Filters.GenreFilter(),
    )

    private fun buildFilteredUrl(page: Int, filters: AnimeFilterList): String {
        val builder = "$baseUrl/anime/?page=$page".toHttpUrlOrNull()!!.newBuilder()
        filters.forEach { filter ->
            when (filter) {
                is Filters.OrderByFilter -> if (!filter.isDefault()) builder.setQueryParameter("order", filter.toUriPart())
                is Filters.StatusFilter -> if (!filter.isDefault()) builder.setQueryParameter("status", filter.toUriPart())
                is Filters.TypeFilter -> if (!filter.isDefault()) builder.setQueryParameter("type", filter.toUriPart())
                is Filters.SubFilter -> if (!filter.isDefault()) builder.setQueryParameter("sub", filter.toUriPart())
                is Filters.GenreFilter -> filter.getIncluded().forEach { builder.addQueryParameter("genre[]", it) }
                else -> {}
            }
        }
        return builder.toString()
    }

    private fun parseAnimeListPage(response: Response): AnimesPage {
        val doc = response.asJsoup()
        val animes = doc.select("article.bs").mapNotNull { element ->
            val href = element.selectFirst("a")?.attr("href").orEmpty()
            val path = href.toHttpUrlOrNull()?.encodedPath ?: href
            // Skip layout widgets (trending slider, etc.): real entries link to /anime/{slug}/
            if (!path.startsWith("/anime/") || path == "/anime/") return@mapNotNull null
            val title = element.selectFirst("div.tt h2, div.tt")?.text()?.trim()
                ?: element.selectFirst("a")?.attr("title")?.trim()
                ?: ""
            if (title.isBlank()) return@mapNotNull null

            SAnime.create().apply {
                url = path
                this.title = title
                thumbnail_url = UrlUtils.fixUrl(element.selectFirst("img")?.attr("src") ?: "", baseUrl)
                fetch_type = FetchType.Episodes
            }
        }
        val hasNext = doc.selectFirst("div.hpage a.r") != null
        return AnimesPage(animes, hasNext)
    }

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
            client.newCall(GET(baseUrl + anime.url, headers)).execute().use { it.asJsoup() }
        }

        val updatedAnime = if (fetchDetails) parseAnimeDetails(doc, anime) else anime
        val updatedEpisodes = if (fetchEpisodes) parseEpisodeList(doc, anime) else episodes
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun parseAnimeDetails(doc: Document, anime: SAnime): SAnime {
        val statusRaw = doc.selectFirst("div.spe span:containsOwn(Status:)")?.text()
            ?.substringAfter("Status:")?.trim().orEmpty()
        val studio = doc.selectFirst("div.spe span:has(a[href*=studio]) a")?.text()?.trim()
        val ratingText = doc.selectFirst("div.rt div.rating strong")?.text()?.trim()
        val altTitles = doc.selectFirst("span.alter")?.text()?.trim().orEmpty()

        return SAnime.create().apply {
            url = anime.url
            title = doc.selectFirst("h1.entry-title")?.text()?.trim() ?: anime.title
            thumbnail_url = UrlUtils.fixUrl(
                doc.selectFirst("div.thumbook div.thumb img")?.attr("src") ?: anime.thumbnail_url ?: "",
                baseUrl,
            )
            genre = doc.select("div.genxed a").joinToString(", ") { it.text().trim() }
            status = when (statusRaw.lowercase()) {
                "ongoing" -> SAnime.ONGOING
                "completed" -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
            author = studio

            val synopsis = doc.selectFirst("div.entry-content[itemprop=description]")?.text()?.trim()
            val shortDesc = doc.selectFirst("div.info-content div.desc")?.text()?.trim()
            val baseDescription = when {
                !synopsis.isNullOrBlank() -> synopsis
                !shortDesc.isNullOrBlank() -> shortDesc
                else -> anime.description
            }

            description = buildString {
                val score = ratingText?.substringAfter("Rating")?.trim()?.toDoubleOrNull()
                if (score != null && score > 0.0) append("★ %.2f".format(score))
                if (altTitles.isNotBlank()) append("\n\nAlternate titles: $altTitles")
                if (!baseDescription.isNullOrBlank()) append("\n\n$baseDescription")
            }.trim()
        }
    }

    // ============================== Episodes ==============================
    // Note: SEpisode.url MUST be permanent and deterministic ("${anime.url}#ep=$e").
    // Never embed dynamic tokens in SEpisode.url to avoid Tachiyomi/AniZen database invalidation cycles.
    // Episode numbering: For Season 1, episode_number MUST start at 1.0f (never with a +1000 base offset).
    private fun parseEpisodeList(doc: Document, anime: SAnime): List<SEpisode> = doc.select("div.eplister ul li").mapNotNull { element ->
        val numText = element.selectFirst("div.epl-num")?.text()?.trim().orEmpty()
        if (numText.isBlank()) return@mapNotNull null

        val epNum = numText.toFloatOrNull()
            ?: Regex("""\d+(\.\d+)?""").find(numText)?.value?.toFloatOrNull()
            ?: 0f

        val subStatus = element.selectFirst("div.epl-sub span")?.attr("class").orEmpty()

        SEpisode.create().apply {
            url = "${anime.url}#ep=${epNum.displayString()}"
            name = "Episode ${epNum.displayString()}"
            episode_number = epNum
            scanlator = when {
                subStatus.contains("Dub", ignoreCase = true) -> "Dub"
                subStatus.contains("Raw", ignoreCase = true) -> "RAW"
                else -> "Sub"
            }

            val dateStr = element.selectFirst("div.epl-date")?.text()?.trim().orEmpty()
            if (dateStr.isNotBlank()) {
                date_upload = runCatching { DATE_FORMAT.parse(dateStr)?.time ?: 0L }.getOrDefault(0L)
            }
        }
    }.sortedByDescending { it.episode_number } // Aniyomi requires descending order

    private fun Float.displayString(): String = if (this == toInt().toFloat()) toInt().toString() else toString()

    // ============================ Video Links =============================
    // 2-Tier Model:
    // 1. fetchHosterList(episode) returns List<Hoster> representing server folders (e.g. "HD-1", "Omega", "Moon").
    // 2. fetchVideoList(hoster) resolves and returns List<Video> with qualities.
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val numText = episode.url.substringAfter("#ep=", "")
        if (numText.isBlank()) return emptyList()

        val directDoc = withContext(Dispatchers.IO) {
            client.newCall(GET(resolveEpisodePageUrl(episode, numText), headers)).execute().use { response ->
                if (response.isSuccessful) response.asJsoup() else null
            }
        }
        if (directDoc != null) return parseHosters(directDoc)

        // Fallback: locate the episode permalink on the series page by its number
        val seriesDoc = withContext(Dispatchers.IO) {
            client.newCall(GET(baseUrl + episode.url.substringBefore("#"), headers)).execute().use { it.asJsoup() }
        }
        val href = seriesDoc.select("div.eplister ul li")
            .firstOrNull { it.selectFirst("div.epl-num")?.text()?.trim()?.let(::normalizeNumber) == numText }
            ?.selectFirst("a")?.attr("href")
            ?: return emptyList()

        val epDoc = withContext(Dispatchers.IO) {
            client.newCall(GET(UrlUtils.fixUrl(href, baseUrl), headers)).execute().use { resp ->
                if (resp.isSuccessful) resp.asJsoup() else null
            }
        } ?: return emptyList()
        return parseHosters(epDoc)
    }

    private fun parseHosters(doc: Document): List<Hoster> {
        val excludedServers = preferences.getStringSet(PREF_EXCLUDE_SERVERS_KEY, emptySet()) ?: emptySet()
        val hosters = doc.select("select.mirror option").mapNotNull { option ->
            val encoded = option.attr("value")
            if (encoded.isBlank()) return@mapNotNull null

            val serverName = option.text().trim()
            if (serverName.isBlank() || serverName in excludedServers) return@mapNotNull null

            val embedUrl = decodeEmbedUrl(encoded) ?: return@mapNotNull null

            Hoster(
                hosterName = serverName,
                hosterUrl = embedUrl,
            )
        }

        val prefServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT
        return hosters.sortedByDescending { it.hosterName.contains(prefServer, ignoreCase = true) }
    }

    /** Mirror options carry a base64-encoded `<iframe src="...">` snippet. */
    private fun decodeEmbedUrl(encoded: String): String? {
        val cleanEncoded = encoded.trim()
        val html = runCatching {
            val clean = cleanEncoded.replace('-', '+').replace('_', '/')
            val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
            String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull() ?: return null

        val rawUrl = Regex("""iframe[^>]+src=["']([^"']+)["']""")
            .find(html)?.groupValues?.get(1)?.trim()?.replace("&amp;", "&")
            ?: return null

        return when {
            rawUrl.startsWith("http://") || rawUrl.startsWith("https://") -> rawUrl
            rawUrl.startsWith("//") -> "https:$rawUrl"
            rawUrl.startsWith("/") -> "$baseUrl$rawUrl"
            else -> null
        }
    }

    /**
     * Rebuilds the episode post permalink from its permanent anchor:
     * "/anime/{slug}/#ep={n}" -> "/{slug}-episode-{n}/" (WP slugs hyphenate decimals, e.g. 12.5 -> 12-5).
     */
    private fun resolveEpisodePageUrl(episode: SEpisode, numText: String): String {
        val slug = episode.url.substringBefore("#").trimEnd('/').substringAfterLast('/')
        return "$baseUrl/$slug-episode-${numText.replace('.', '-')}/"
    }

    private fun normalizeNumber(text: String): String {
        val value = text.toFloatOrNull() ?: return text
        return value.displayString()
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val embedUrl = hoster.hosterUrl
        val url = embedUrl.toHttpUrlOrNull() ?: return emptyList()

        val videos = when {
            // "HD-1" / "HD-2": wrapper page that embeds a MegaPlay stream
            url.encodedPath.contains("newplayer.php") || hoster.hosterName.startsWith("HD-", ignoreCase = true) || url.host.contains("megaplay") ->
                megaPlayVideos(hoster, embedUrl)

            // Direct HLS player wrapper
            url.encodedPath.contains("player.php") && !url.queryParameter("m3u8").isNullOrBlank() ->
                extractPlayerPhpVideos(hoster, url)

            // "Omega": VidMoly
            url.host.contains("vidmoly") ->
                vidmolyExtractor.videosFromUrl(embedUrl)

            // "Moon": Byse
            url.encodedPath.startsWith("/e/") || url.host.contains("byse") ->
                byseExtractor.videosFromUrl(embedUrl)

            else ->
                universalExtractor.videosFromUrl(embedUrl, headers)
        }

        return videos.sortVideos()
    }

    private fun extractPlayerPhpVideos(hoster: Hoster, url: HttpUrl): List<Video> {
        val m3u8Url = url.queryParameter("m3u8") ?: return emptyList()
        val subtitleUrl = url.queryParameter("subtitle")
        val subtitles = if (!subtitleUrl.isNullOrBlank()) {
            listOf(Track(subtitleUrl, "English"))
        } else {
            emptyList()
        }
        val videoHeaders = headers.newBuilder()
            .set("Referer", "https://${url.host}/")
            .build()
        return runCatching {
            playlistUtils.extractFromHls(
                playlistUrl = m3u8Url,
                referer = "https://${url.host}/",
                masterHeaders = videoHeaders,
                videoHeaders = videoHeaders,
                videoNameGen = { quality -> quality },
                subtitleList = subtitles,
            )
        }.getOrNull().orEmpty().ifEmpty {
            listOf(
                Video(
                    videoUrl = m3u8Url,
                    videoTitle = "Auto",
                    headers = videoHeaders,
                    subtitleTracks = subtitles,
                ),
            )
        }
    }

    /**
     * Resolves the MegaPlay stream chain:
     * 1. wrapper page (newplayer.php) -> iframe src on megaplay.buzz/stream/...
     * 2. stream page -> data-id
     * 3. getSources?id=... -> master HLS playlist (decrypted from enc if needed) + subtitle tracks
     */
    private suspend fun megaPlayVideos(hoster: Hoster, wrapperUrl: String): List<Video> {
        val pageHeaders = headers.newBuilder()
            .set("Referer", "$baseUrl/")
            .build()

        val wrapperDoc = runCatching {
            client.newCall(GET(wrapperUrl, pageHeaders)).execute().asJsoup()
        }.getOrNull() ?: return emptyList()

        val rawStreamUrl = wrapperDoc.selectFirst("iframe")?.attr("src")
            ?.takeIf { it.isNotBlank() }
            ?: wrapperUrl.takeIf { it.contains("stream") }
            ?: return emptyList()

        val streamUrl = when {
            rawStreamUrl.startsWith("//") -> "https:$rawStreamUrl"
            rawStreamUrl.startsWith("/") -> "https://megaplay.buzz$rawStreamUrl"
            else -> rawStreamUrl
        }

        var streamUri = streamUrl.toHttpUrlOrNull() ?: return emptyList()
        var streamOrigin = "https://${streamUri.host}"

        var streamDoc = runCatching {
            val resp = client.newCall(GET(streamUrl, pageHeaders)).execute()
            if (resp.isSuccessful) resp.asJsoup() else null
        }.getOrNull()

        // Fallback for dead or 404 mirrors (e.g. vidwish.live -> megaplay.buzz)
        if ((streamDoc == null || streamDoc.selectFirst("[data-id]") == null) &&
            streamUri.host.contains("vidwish", ignoreCase = true)
        ) {
            val fallbackUrl = streamUrl.replace(streamUri.host, "megaplay.buzz")
            val fallbackDoc = runCatching {
                val resp = client.newCall(GET(fallbackUrl, pageHeaders)).execute()
                if (resp.isSuccessful) resp.asJsoup() else null
            }.getOrNull()
            if (fallbackDoc != null && (fallbackDoc.selectFirst("[data-id]") != null || fallbackDoc.outerHtml().contains("File "))) {
                streamDoc = fallbackDoc
                streamUri = fallbackUrl.toHttpUrlOrNull() ?: streamUri
                streamOrigin = "https://${streamUri.host}"
            }
        }

        if (streamDoc == null) return emptyList()

        val streamId = streamDoc.selectFirst("[data-id]")?.attr("data-id")
            ?: Regex("""<title>File (\d+)""").find(streamDoc.outerHtml())?.groupValues?.get(1)
            ?: Regex("""data-id=["']([^"']+)["']""").find(streamDoc.outerHtml())?.groupValues?.get(1)
            ?: return emptyList()

        val sourcesHeaders = headers.newBuilder()
            .set("Referer", "https://${streamUri.host}/")
            .add("X-Requested-With", "XMLHttpRequest")
            .build()

        val sources = runCatching {
            client.newCall(GET("$streamOrigin/stream/getSources?id=$streamId&id=$streamId", sourcesHeaders))
                .execute().use { it.parseAs<MegaPlaySources>(json) }
        }.getOrNull() ?: return emptyList()

        val masterUrl = sources.sources?.file?.takeIf { it.isNotBlank() }
            ?: sources.enc?.takeIf { it.isNotBlank() }?.let { decryptMegaPlayFileUrl(it, streamOrigin) }
            ?: return emptyList()

        val subtitleTracks = sources.tracks
            ?.filter { it.kind == "captions" && !it.file.isNullOrBlank() && !it.label.isNullOrBlank() }
            ?.map { Track(it.file!!, it.label!!) }
            ?: emptyList()

        val videoHeaders = headers.newBuilder()
            .set("Referer", "$streamOrigin/")
            .build()

        val videos = runCatching {
            playlistUtils.extractFromHls(
                masterUrl,
                referer = "$streamOrigin/",
                masterHeaders = videoHeaders,
                videoHeaders = videoHeaders,
                videoNameGen = { quality -> quality },
                subtitleList = subtitleTracks,
            )
        }.getOrNull().orEmpty().ifEmpty {
            listOf(
                Video(
                    videoUrl = masterUrl,
                    videoTitle = "Auto",
                    headers = videoHeaders,
                    subtitleTracks = subtitleTracks,
                ),
            )
        }

        // MegaPlay serves MPEG-TS segments under rotating fake image extensions
        // (.jpg/.html/.js/...). FFmpeg-based players (mpv, Aniyomi's engine) probe
        // the segment demuxer from the URL suffix, pick image2/mjpeg for those,
        // and fail with "Invalid data found" in a repeating glitch loop. The
        // local relay re-serves every segment with a .ts-terminated URL and the
        // CDN's required Referer; processVideo() falls back to the direct CDN
        // URL when the relay cannot start.
        val relay = megaPlayProxy
        return videos.map { relay.processVideo(it, "$streamOrigin/") }
    }

    @Volatile
    private var megaPlayKeyMaterial: ByteArray = MEGAPLAY_DEFAULT_KEY

    @Volatile
    private var megaPlayIvMaterial: ByteArray = MEGAPLAY_DEFAULT_IV

    private fun decryptMegaPlayFileUrl(enc: String, origin: String = "https://megaplay.buzz"): String? {
        decryptMegaPlayOnce(enc, megaPlayKeyMaterial, megaPlayIvMaterial)?.let { return it }
        refreshMegaPlayKeyMaterial(origin)
        return decryptMegaPlayOnce(enc, megaPlayKeyMaterial, megaPlayIvMaterial)
    }

    private fun decryptMegaPlayOnce(enc: String, key: ByteArray, iv: ByteArray): String? = runCatching {
        val clean = enc.replace('-', '+').replace('_', '/')
        val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
        val data = Base64.decode(padded, Base64.DEFAULT)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            IvParameterSpec(iv),
        )
        val plain = String(cipher.doFinal(data), Charsets.UTF_8)
        plain.parseAs<MegaPlayFileDto>().file?.takeIf { it.isNotBlank() }
            ?: Regex("""["']file["']\s*:\s*["']([^"']+)["']""").find(plain)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /** Re-reads the literals from `lib/newclient.min.js`, keeping the current pair on failure. */
    private fun refreshMegaPlayKeyMaterial(origin: String = "https://megaplay.buzz") = runCatching {
        val jsHeaders = headers.newBuilder()
            .set("Referer", "$origin/")
            .build()
        val js = client.newCall(GET("$origin/lib/newclient.min.js", jsHeaders)).execute()
            .use { it.body.string() }
        MEGAPLAY_KEY_REGEX.find(js)?.let { match ->
            val literal = match.groupValues[1].ifEmpty { match.groupValues[2] }
            if (literal.isNotBlank()) {
                megaPlayKeyMaterial = literal.toByteArray(Charsets.UTF_8).copyOf(32)
            }
        }
        MEGAPLAY_IV_REGEX.find(js)?.let { match ->
            val literal = match.groupValues[1].ifEmpty { match.groupValues[2] }
            val bytes = literal.toByteArray(Charsets.UTF_8)
            if (bytes.size == 16) megaPlayIvMaterial = bytes
        }
    }.let { }

    @Serializable
    private data class MegaPlaySources(
        val sources: MegaPlayFileDto? = null,
        val tracks: List<MegaPlayTrack>? = null,
        val enc: String? = null,
    )

    @Serializable
    private data class MegaPlayFileDto(
        val file: String? = null,
    )

    @Serializable
    private data class MegaPlayTrack(
        val file: String? = null,
        val label: String? = null,
        val kind: String? = null,
    )

    // ============================ Preferences =============================
    override fun List<Video>.sortVideos(): List<Video> {
        val prefServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT
        val prefQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT

        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(prefServer, ignoreCase = true) }
                .thenByDescending { it.videoTitle.contains(prefQuality, ignoreCase = true) }
                .thenByDescending { it.resolution ?: 0 },
        )
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred Server",
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
            entries = SERVER_ENTRIES,
            entryValues = SERVER_ENTRIES,
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred Quality",
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
            entries = listOf("1080", "720", "480", "360"),
            entryValues = listOf("1080", "720", "480", "360"),
        )
        screen.addSetPreference(
            key = PREF_EXCLUDE_SERVERS_KEY,
            title = "Exclude Servers",
            summary = "Select servers to hide from playback",
            entries = SERVER_ENTRIES,
            entryValues = SERVER_ENTRIES,
            default = emptySet(),
        )
    }

    companion object {
        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "HD-1"
        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private const val PREF_EXCLUDE_SERVERS_KEY = "pref_exclude_servers"

        private val SERVER_ENTRIES = listOf("HD-1", "HD-2", "Omega", "Moon")

        private val DATE_FORMAT = SimpleDateFormat("MMMM d, yyyy", Locale.US)

        private val MEGAPLAY_DEFAULT_KEY: ByteArray =
            "i?LMTAx0Q6,:}50U".toByteArray(Charsets.UTF_8).copyOf(32)

        private val MEGAPLAY_DEFAULT_IV: ByteArray =
            "W0;27ToaUpl_P%'c".toByteArray(Charsets.UTF_8)

        private val MEGAPLAY_KEY_REGEX =
            Regex("""\[\s*["']trustAesKey["']\s*,\s*["']TRUST_AES_KEY["']\s*\]\s*,\s*(?:"([^"]*)"|'([^']*)')""")

        private val MEGAPLAY_IV_REGEX =
            Regex("""\[\s*["']trustAesIv["']\s*,\s*["']TRUST_AES_IV["']\s*\]\s*,\s*(?:"([^"]*)"|'([^']*)')""")
    }
}
