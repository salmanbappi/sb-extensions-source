package eu.kanade.tachiyomi.animeextension.en.allanime

import android.content.SharedPreferences
import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animeextension.en.allanime.extractors.AllAnimeExtractor
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.doodextractor.DoodExtractor
import eu.kanade.tachiyomi.lib.filemoonextractor.FilemoonExtractor
import eu.kanade.tachiyomi.lib.gogostreamextractor.GogoStreamExtractor
import eu.kanade.tachiyomi.lib.mp4uploadextractor.Mp4uploadExtractor
import eu.kanade.tachiyomi.lib.okruextractor.OkruExtractor
import eu.kanade.tachiyomi.lib.streamlareextractor.StreamlareExtractor
import eu.kanade.tachiyomi.lib.streamwishextractor.StreamWishExtractor
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.bodyString
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonBody
import keiyoushi.utils.toJsonString
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Source
abstract class AllAnime :
    AniSource(),
    ConfigurableAnimeSource {

    override val baseUrl by lazy { "${preferences.siteUrl}/anime" }

    private val apiUrl by lazy { preferences.apiUrl }

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()

    override fun headersBuilder() = super.headersBuilder()
        .set("Referer", "$baseUrl/")

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        val data = buildJsonObject {
            putJsonObject("variables") {
                put("type", "anime")
                put("size", PAGE_SIZE)
                put("dateRange", 7)
                put("page", page)
            }
            put("query", POPULAR_QUERY)
        }
        client.newCall(buildPost(data)).execute().use { parsePopularAnime(it) }
    }

    private fun parsePopularAnime(response: Response): AnimesPage {
        val parsed = response.parseAs<PopularResult>()

        val animeList = (parsed.data?.queryPopular?.recommendations ?: emptyList()).mapNotNull {
            if (it.anyCard == null) return@mapNotNull null
            SAnime.create().apply {
                title = when (preferences.titleStyle) {
                    "romaji" -> it.anyCard.name
                    "eng" -> it.anyCard.englishName
                    else -> it.anyCard.nativeName
                } ?: it.anyCard.name
                thumbnail_url = it.anyCard.thumbnail?.let(::thumbnailUrl)
                url = "${it.anyCard.id}<&sep>${it.anyCard.slugTime ?: ""}<&sep>${it.anyCard.name.slugify()}"
            }
        }

        return AnimesPage(animeList, animeList.size == PAGE_SIZE)
    }

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        val data = buildJsonObject {
            putJsonObject("variables") {
                putJsonObject("search") {
                    put("allowAdult", true)
                    put("allowUnknown", true)
                }
                put("limit", PAGE_SIZE)
                put("page", page)
                put("translationType", preferences.subPref)
                put("countryOrigin", "ALL")
            }
            put("query", SEARCH_QUERY)
        }
        client.newCall(buildPost(data)).execute().use { parseAnime(it) }
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        val filters = AllAnimeFilters.getSearchParameters(filters)

        val data = buildJsonObject {
            putJsonObject("variables") {
                putJsonObject("search") {
                    if (query.isNotBlank()) put("query", query)
                    put("allowAdult", true)
                    put("allowUnknown", true)
                    filters.sortBy.takeIf { it != "Recent" && it.isNotBlank() }?.let { put("sortBy", it) }
                    filters.season.takeIf { it != "all" && it.isNotBlank() }?.let { put("season", it) }
                    filters.releaseYear.toIntOrNull()?.let { put("year", it) }
                    if (filters.genres != "all" && filters.genres.isNotBlank()) {
                        put("genres", filters.genres.parseAs<JsonElement>())
                        put("excludeGenres", buildJsonArray { })
                    }
                    if (filters.types != "all" && filters.types.isNotBlank()) put("types", filters.types.parseAs<JsonElement>())
                }
                put("limit", PAGE_SIZE)
                put("page", page)
                put("translationType", preferences.subPref)
                put("countryOrigin", filters.origin)
            }
            put("query", SEARCH_QUERY)
        }
        client.newCall(buildPost(data)).execute().use { parseAnime(it) }
    }

    override val hasRelatedAnime = true
    override val relatedAnimeBySearch = false

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> = withContext(Dispatchers.IO) {
        val currentId = anime.url.split("<&sep>").firstOrNull().orEmpty()
        if (currentId.isBlank()) return@withContext emptyList()

        val relatedData = buildJsonObject {
            putJsonObject("variables") {
                put("_id", currentId)
            }
            put("query", RELATED_SHOWS_QUERY)
        }
        val relatedShows = client.newCall(buildPost(relatedData)).execute().use {
            it.parseAs<RelatedShowsResult>()
        }.data?.show?.relatedShows
            .orEmpty()
            .filter { rel ->
                val showId = rel.showId
                !showId.isNullOrBlank() &&
                    showId != currentId &&
                    !rel.relation.equals("adaptation", ignoreCase = true)
            }

        if (relatedShows.isEmpty()) return@withContext emptyList()

        val ids = relatedShows.mapNotNull { it.showId }.distinct()
        val showsData = buildJsonObject {
            putJsonObject("variables") {
                put(
                    "ids",
                    buildJsonArray {
                        ids.forEach { add(JsonPrimitive(it)) }
                    },
                )
            }
            put("query", SHOWS_WITH_IDS_QUERY)
        }
        val showMap = client.newCall(buildPost(showsData)).execute().use {
            it.parseAs<ShowsWithIdsResult>()
        }.data?.showsWithIds
            .orEmpty()
            .associateBy { it.id }

        val relationOrder = listOf(
            "sequel",
            "prequel",
            "parent",
            "side story",
            "spin-off",
            "alternative version",
            "summary",
            "other",
        )

        relatedShows
            .groupBy { it.relation?.lowercase()?.ifBlank { "other" } ?: "other" }
            .entries
            .sortedBy { (rel, _) -> relationOrder.indexOf(rel).takeIf { it >= 0 } ?: relationOrder.size }
            .mapNotNull { (rel, items) ->
                val animes = items.mapNotNull { it.showId?.let(showMap::get)?.toSAnime() }.distinctBy { it.url }
                if (animes.isEmpty()) return@mapNotNull null
                val label = rel.split(" ").joinToString(" ") { word ->
                    word.replaceFirstChar { ch -> ch.uppercaseChar() }
                }
                Related(label, animes)
            }
    }

    // ============================== Filters ===============================

    override fun getFilterList(): AnimeFilterList = AllAnimeFilters.FILTER_LIST

    // =========================== Anime Details & Episodes ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = withContext(Dispatchers.IO) {
        if (!fetchDetails && !fetchEpisodes) {
            return@withContext SAnimeUpdate(anime, episodes)
        }

        val showId = anime.url.split("<&sep>").first()
        val detailsDeferred = if (fetchDetails) {
            async {
                val data = buildJsonObject {
                    putJsonObject("variables") { put("_id", showId) }
                    put("query", DETAILS_QUERY)
                }
                client.newCall(buildPost(data)).execute().use { parseDetails(it) }
            }
        } else {
            null
        }

        val episodesDeferred = if (fetchEpisodes) {
            async {
                val data = buildJsonObject {
                    putJsonObject("variables") { put("_id", showId) }
                    put("query", EPISODES_QUERY)
                }
                client.newCall(buildPost(data)).execute().use { parseEpisodes(it) }
            }
        } else {
            null
        }

        SAnimeUpdate(
            anime = detailsDeferred?.await() ?: anime,
            episodes = episodesDeferred?.await() ?: episodes,
        )
    }

    override fun getAnimeUrl(anime: SAnime): String {
        val (id, time, _) = anime.url.split("<&sep>")
        val siteUrl = preferences.siteUrl

        return "$siteUrl/bangumi/$id"
    }

    private fun parseDetails(response: Response): SAnime {
        val show = response.parseAs<DetailsResult>().data?.show

        return SAnime.create().apply {
            genre = show?.genres?.joinToString()
            status = parseStatus(show?.status)
            author = show?.studios?.firstOrNull()
            description = buildString {
                append(
                    Jsoup.parseBodyFragment(
                        show?.description?.replace("<br>", "br2n") ?: "",
                    ).text().replace("br2n", "\n"),
                )
                append("\n\n")
                append("Type: ${show?.type ?: "Unknown"}")
                append("\nAired: ${show?.season?.quarter ?: "-"} ${show?.season?.year ?: "-"}")
                append("\nScore: ${show?.score ?: "-"}★")
            }
            initialized = true
        }
    }

    private fun parseEpisodes(response: Response): List<SEpisode> {
        val subPref = preferences.subPref
        val medias = response.parseAs<SeriesResult>()

        val episodesDetail = if (subPref == "sub") {
            medias.data?.show?.availableEpisodesDetail?.sub
        } else {
            medias.data?.show?.availableEpisodesDetail?.dub
        } ?: emptyList()

        val showId = medias.data?.show?.id ?: ""
        if (showId.isBlank() || episodesDetail.isEmpty()) return emptyList()
        val fillerEpisodes = medias.data?.episodeInfos
            ?.mapNotNull { info ->
                val epNum = info.episodeIdNum ?: return@mapNotNull null
                val isFiller = info.notes?.substringAfter("<note-split>", "")
                    ?.startsWith("Filler", ignoreCase = true) == true
                if (isFiller) epNum else null
            }
            ?.toSet()
            ?: emptySet()

        return episodesDetail.map { ep ->
            val epNum = ep.toFloatOrNull()
            val numName = ep.toIntOrNull() ?: (epNum ?: "1")

            SEpisode.create().apply {
                episode_number = epNum ?: 0F
                fillermark = epNum != null && epNum in fillerEpisodes
                name = "Episode $numName ($subPref)"
                url = buildJsonObject {
                    putJsonObject("variables") {
                        put("showId", showId)
                        put("translationType", subPref)
                        put("episodeString", ep)
                    }
                }.toJsonString()
            }
        }
    }

    // ============================ Video Links =============================

    private fun buildStreamRequest(episode: SEpisode): Request {
        val variables = episode.url.parseAs<JsonObject>()["variables"]!!.jsonObject

        val extensions = buildJsonObject {
            putJsonObject("persistedQuery") {
                put("version", 1)
                put("sha256Hash", STREAM_HASH)
            }
        }

        val url = apiUrl.toHttpUrl().newBuilder().apply {
            addPathSegment("api")
            addQueryParameter("variables", variables.toJsonString())
            addQueryParameter("extensions", extensions.toJsonString())
        }.build().toString()

        return GET(url, headers)
    }

    private val allAnimeExtractor by lazy { AllAnimeExtractor(client, headers) }
    private val gogoStreamExtractor by lazy { GogoStreamExtractor(client) }
    private val doodExtractor by lazy { DoodExtractor(client) }
    private val okruExtractor by lazy { OkruExtractor(client) }
    private val mp4uploadExtractor by lazy { Mp4uploadExtractor(client) }
    private val streamlareExtractor by lazy { StreamlareExtractor(client) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val streamwishExtractor by lazy { StreamWishExtractor(client, headers) }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = withContext(Dispatchers.IO) {
        val responseBody = client.newCall(buildStreamRequest(episode)).execute().use { response ->
            if (!response.isSuccessful) return@withContext emptyList()
            response.bodyString()
        }
        if (responseBody.isBlank()) return@withContext emptyList()

        // 1. Check for encrypted response (tobeparsed present)
        val tobeparsed = runCatching {
            responseBody.parseAs<EncryptedEpisodeResult>().data?.tobeparsed
        }.getOrNull()

        // 2. If encrypted, decrypt directly (errors surface to user); otherwise parse as plain text
        val sourceUrls = if (!tobeparsed.isNullOrBlank()) {
            val decrypted = decryptTobeparsed(tobeparsed)
            if (decrypted.isBlank()) {
                null
            } else {
                decrypted.parseAs<DecryptedEpisodeResult>().episode?.sourceUrls
            }
        } else {
            runCatching {
                responseBody.parseAs<EpisodeResult>().data?.episode?.sourceUrls
            }.getOrNull()
        } ?: emptyList()

        val hosterSelection = preferences.getHosters
        val altHosterSelection = preferences.getAltHosters

        // list of alternative hosters
        val mappings = listOf(
            "vidstreaming" to listOf("vidstreaming", "https://gogo", "playgo1.cc", "playtaku", "vidcloud"),
            "doodstream" to listOf("dood"),
            "okru" to listOf("ok.ru", "okru"),
            "mp4upload" to listOf("mp4upload.com"),
            "streamlare" to listOf("streamlare.com"),
            "filemoon" to listOf("filemoon", "moonplayer"),
            "streamwish" to listOf("wish"),
        )

        val serverList = mutableListOf<Server>()
        sourceUrls.forEach { video ->
            val rawSourceUrl = video.sourceUrl ?: return@forEach
            val videoUrl = rawSourceUrl.decryptSource()

            val matchingMapping = mappings.firstOrNull { (altHoster, urlMatches) ->
                altHosterSelection.contains(altHoster) && videoUrl.containsAny(urlMatches)
            }

            when {
                videoUrl.startsWith("/apivtwo/") && INTERAL_HOSTER_NAMES.any {
                    Regex("""\b${it.lowercase()}\b""").find(video.sourceName?.lowercase() ?: "") != null &&
                        hosterSelection.contains(it.lowercase())
                } ->
                    Server(videoUrl, "internal ${video.sourceName}", video.priority)
                        .let(serverList::add)

                altHosterSelection.contains("player") && video.type == "player" ->
                    Server(videoUrl, "player@${video.sourceName}", video.priority)
                        .let(serverList::add)

                matchingMapping != null ->
                    Server(videoUrl, matchingMapping.first, video.priority)
                        .let(serverList::add)
            }
        }

        // Fetch and cache the endpoint BEFORE returning hosters
        val iframeEndpoint = runCatching {
            client.newCall(GET("${preferences.siteUrl}/getVersion")).execute().use {
                it.parseAs<AllAnimeExtractor.VersionResponse>()
            }.episodeIframeHead ?: FALLBACK_PLAYER_DOMAIN
        }.getOrDefault(FALLBACK_PLAYER_DOMAIN)

        val prefServer = preferences.prefServer
        serverList
            .sortedWith(
                compareByDescending<Server> {
                    if (prefServer == "site_default") {
                        it.priority
                    } else if (it.sourceName.contains(prefServer, true)) {
                        1f
                    } else {
                        0f
                    }
                }.thenByDescending { it.priority },
            )
            .map { server ->
                val displayName = server.sourceName
                    .removePrefix("internal ")
                    .replace("player@", "Player ")
                Hoster(
                    hosterName = displayName,
                    hosterUrl = "${server.sourceName}|$iframeEndpoint|${server.sourceUrl}",
                )
            }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val parts = hoster.hosterUrl.split("|", limit = 3)
        val sName = parts.getOrNull(0) ?: return@withContext emptyList()
        val iframeEndpoint = parts.getOrNull(1) ?: FALLBACK_PLAYER_DOMAIN
        val sourceUrl = parts.getOrNull(2) ?: return@withContext emptyList()

        val videos = when {
            sName.startsWith("internal ") -> {
                allAnimeExtractor.videoFromUrl(sourceUrl, sName, iframeEndpoint)
            }

            sName.startsWith("player@") -> {
                val videoHeaders = headers.newBuilder().apply {
                    add("Accept", "video/webm,video/ogg,video/*;q=0.9,application/ogg;q=0.7,audio/*;q=0.6,*/*;q=0.5")
                    add("Host", sourceUrl.toHttpUrl().host)
                    add("Referer", "$iframeEndpoint/")
                }.build()

                listOf(
                    Video(
                        videoUrl = sourceUrl,
                        videoTitle = "Original (player ${sName.substringAfter("player@")})",
                        headers = videoHeaders,
                    ),
                )
            }

            sName == "vidstreaming" -> {
                gogoStreamExtractor.videosFromUrl(sourceUrl.replace(Regex("^//"), "https://"))
            }

            sName == "doodstream" || sName == "dood" -> {
                doodExtractor.videosFromUrl(sourceUrl)
            }

            sName == "okru" -> {
                okruExtractor.videosFromUrl(sourceUrl)
            }

            sName == "mp4upload" -> {
                mp4uploadExtractor.videosFromUrl(sourceUrl, headers)
            }

            sName == "streamlare" -> {
                streamlareExtractor.videosFromUrl(sourceUrl)
            }

            sName == "filemoon" -> {
                filemoonExtractor.videosFromUrl(sourceUrl, prefix = "Filemoon:")
            }

            sName == "streamwish" -> {
                streamwishExtractor.videosFromUrl(sourceUrl, videoNameGen = { "StreamWish:$it" })
            }

            else -> emptyList()
        }

        videos.sortVideos()
    }

    // ============================= Utilities ==============================

    private fun String.decryptSource(): String {
        val (hexPayload, keyType) = when {
            startsWith("--") -> substring(2) to 3
            startsWith("#-") -> substring(2) to 2
            startsWith("##") -> substring(2) to 1
            startsWith("-#") -> substring(2) to 4
            startsWith("#") -> substring(1) to 0
            else -> this to null
        }

        val parsedChunks = try {
            hexPayload.chunked(2).map { it.toInt(16) }
        } catch (_: NumberFormatException) {
            return this // Fail fast and return the original string instead of a corrupted decryption
        }

        if (keyType == null) {
            XOR_MASKS.forEach { mask ->
                val decrypted = String(CharArray(parsedChunks.size) { i -> ((parsedChunks[i] xor mask) and 0xFF).toChar() })
                if (decrypted.contains("/clock") || decrypted.contains("http")) return decrypted
            }
            return this
        }

        val mask = XOR_MASKS[keyType]
        return String(CharArray(parsedChunks.size) { i -> ((parsedChunks[i] xor mask) and 0xFF).toChar() })
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.quality
        val subPref = preferences.subPref

        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(quality, true) }
                .thenByDescending { it.videoTitle.contains(subPref, true) },
        )
    }

    private fun buildPost(dataObject: JsonObject): Request {
        val payload = dataObject.toJsonString().toJsonBody()

        val postHeaders = headers.newBuilder().apply {
            add("Accept", "*/*")
            add("Content-Length", payload.contentLength().toString())
            add("Content-Type", payload.contentType().toString())
            add("Host", apiUrl.toHttpUrl().host)
            add("Origin", GRAPHQL_ORIGIN)
            add("Referer", "$GRAPHQL_ORIGIN/")
        }.build()

        return POST("$apiUrl/api", headers = postHeaders, body = payload)
    }

    data class Server(
        val sourceUrl: String,
        val sourceName: String,
        val priority: Float,
    )

    private fun parseStatus(string: String?): Int = when (string) {
        "Releasing" -> SAnime.ONGOING
        "Finished" -> SAnime.COMPLETED
        "Not Yet Released" -> SAnime.ONGOING
        else -> SAnime.UNKNOWN
    }

    private fun String.slugify(): String = this.replace("""[^a-zA-Z0-9]""".toRegex(), "-")
        .replace("""-{2,}""".toRegex(), "-")
        .lowercase()

    private fun parseAnime(response: Response): AnimesPage {
        val parsed = response.parseAs<SearchResult>()

        val animeList = (parsed.data?.shows?.edges ?: emptyList()).map { it.toSAnime() }

        return AnimesPage(animeList, animeList.size == PAGE_SIZE)
    }

    private fun SearchResult.SearchResultData.SearchResultShows.SearchResultEdge.toSAnime(): SAnime = SAnime.create().apply {
        title = when (preferences.titleStyle) {
            "romaji" -> name
            "eng" -> englishName
            else -> nativeName
        } ?: name
        thumbnail_url = thumbnail?.let(::thumbnailUrl)
        url = "$id<&sep>${slugTime ?: ""}<&sep>${name.slugify()}"
    }

    private fun thumbnailUrl(url: String): String = if (url.startsWith("https://")) {
        THUMBNAIL_PROXY.format(url.removePrefix("https://"))
    } else {
        THUMBNAIL_PROXY_SUB.format(url)
    }

    private fun String.containsAny(keywords: List<String>): Boolean = keywords.any { this.contains(it) }

    private fun decryptTobeparsed(base64Payload: String): String {
        // 1. Decode the Base64 payload
        val blob = Base64.decode(base64Payload, Base64.DEFAULT)

        // 2. Extract version byte (blob[0]), IV (blob[1..12]), and ciphertext (blob[13+])
        if (blob.size < 13) return ""
        val versionByte = blob[0].toInt() and 0xFF
        val iv = blob.sliceArray(1 until 13)
        val encryptedData = blob.sliceArray(13 until blob.size)

        // 3. Derive the AES-GCM key: SHA-256("${DECRYPT_SECRET}:v${versionByte}")
        val keyBytes = MessageDigest.getInstance(DECRYPT_KEY_ALGO)
            .digest("${DECRYPT_SECRET}:v$versionByte".toByteArray(Charsets.UTF_8))

        // 4. Initialize the AES-GCM Cipher
        val cipher = Cipher.getInstance(DECRYPT_CIPHER_ALGO)
        val gcmSpec = GCMParameterSpec(DECRYPT_TAG_LENGTH, iv)
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, DECRYPT_KEY_TYPE), gcmSpec)

        // 5. Decrypt and return JSON string
        return String(cipher.doFinal(encryptedData), Charsets.UTF_8)
    }

    companion object {
        private const val PAGE_SIZE = 26 // number of items to retrieve when calling API
        private const val GRAPHQL_ORIGIN = "https://youtu-chan.com"
        private val INTERAL_HOSTER_NAMES = arrayOf(
            "Default", "Ac", "Ak", "Kir", "Rab", "Luf-mp4",
            "Si-Hls", "S-mp4", "Ac-Hls", "Uv-mp4", "Pn-Hls",
        )

        private val ALT_HOSTER_NAMES = arrayOf(
            "player",
            "vidstreaming",
            "okru",
            "mp4upload",
            "streamlare",
            "doodstream",
            "filemoon",
            "streamwish",
        )

        private const val THUMBNAIL_PROXY = "https://wp.youtube-anime.com/%s?w=250"
        private const val THUMBNAIL_PROXY_SUB = "https://wp.youtube-anime.com/aln.youtube-anime.com/%s?w=250"

        private const val PREF_SITE_DOMAIN_KEY = "preferred_site_domain"
        private const val PREF_SITE_DOMAIN_DEFAULT = "https://allmanga.to"

        private const val PREF_DOMAIN_KEY = "preferred_domain"
        private const val PREF_DOMAIN_DEFAULT = "https://api.allanime.day"

        private const val FALLBACK_PLAYER_DOMAIN = "https://blog.allanime.day"

        private const val PREF_SERVER_KEY = "preferred_server"
        private val PREF_SERVER_ENTRIES = arrayOf("Site Default") +
            INTERAL_HOSTER_NAMES.sliceArray(1 until INTERAL_HOSTER_NAMES.size) +
            ALT_HOSTER_NAMES
        private val PREF_SERVER_ENTRY_VALUES = arrayOf("site_default") +
            INTERAL_HOSTER_NAMES.sliceArray(1 until INTERAL_HOSTER_NAMES.size).map {
                it.lowercase()
            }.toTypedArray() +
            ALT_HOSTER_NAMES
        private const val PREF_SERVER_DEFAULT = "site_default"

        private const val PREF_HOSTER_KEY = "hoster_selection"
        private val PREF_HOSTER_ENTRY_VALUES = INTERAL_HOSTER_NAMES.map {
            it.lowercase()
        }.toTypedArray()
        private val PREF_HOSTER_DEFAULT = setOf("default", "ac", "ak", "kir", "luf-mp4", "si-hls", "s-mp4", "ac-hls")

        private const val PREF_ALT_HOSTER_KEY = "alt_hoster_selection"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private val PREF_QUALITY_ENTRIES = arrayOf(
            "2160p",
            "1440p",
            "1080p",
            "720p",
            "480p",
            "360p",
            "240p",
            "80p",
        )
        private val PREF_QUALITY_ENTRY_VALUES = PREF_QUALITY_ENTRIES.map {
            it.substringBefore("p")
        }.toTypedArray()
        private const val PREF_QUALITY_DEFAULT = "1080"

        private const val PREF_TITLE_STYLE_KEY = "preferred_title_style"
        private const val PREF_TITLE_STYLE_DEFAULT = "romaji"

        private const val PREF_SUB_KEY = "preferred_sub"
        private const val PREF_SUB_DEFAULT = "sub"

        private const val DECRYPT_SECRET = "Xot36i3lK3"
        private const val DECRYPT_TAG_LENGTH = 128
        private const val DECRYPT_KEY_ALGO = "SHA-256"
        private const val DECRYPT_KEY_TYPE = "AES"
        private const val DECRYPT_CIPHER_ALGO = "AES/GCM/NoPadding"

        // XOR keys indexed by source-URL prefix type: '--'=3  '#-'=2  '##'=1  '-#'=4  '#'=0
        private val XOR_KEYS = arrayOf(
            "allanimenews",
            "1234567890123456789",
            "1234567890123456789012345",
            "s5feqxw21",
            "feqx1",
        )

        // Pre-compute cumulative XOR mask for each key (XOR of all char codes)
        private val XOR_MASKS = XOR_KEYS.map { key ->
            key.fold(0) { mask, ch -> mask xor ch.code }
        }.toIntArray()
    }

    // ============================== Settings ==============================

    @Suppress("UNCHECKED_CAST")
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_SITE_DOMAIN_KEY
            title = "Preferred domain for site (requires app restart)"
            entries = arrayOf("allmanga.to")
            entryValues = arrayOf("https://allmanga.to")
            setDefaultValue(PREF_SITE_DOMAIN_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_DOMAIN_KEY
            title = "Preferred domain (requires app restart)"
            entries = arrayOf("api.allanime.day")
            entryValues = arrayOf("https://api.allanime.day")
            setDefaultValue(PREF_DOMAIN_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred Video Server"
            entries = PREF_SERVER_ENTRIES
            entryValues = PREF_SERVER_ENTRY_VALUES
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        MultiSelectListPreference(screen.context).apply {
            key = PREF_HOSTER_KEY
            title = "Enable/Disable Hosts"
            entries = INTERAL_HOSTER_NAMES
            entryValues = PREF_HOSTER_ENTRY_VALUES
            setDefaultValue(PREF_HOSTER_DEFAULT)
        }.also(screen::addPreference)

        MultiSelectListPreference(screen.context).apply {
            key = PREF_ALT_HOSTER_KEY
            title = "Enable/Disable Alternative Hosts"
            entries = ALT_HOSTER_NAMES
            entryValues = ALT_HOSTER_NAMES
            setDefaultValue(ALT_HOSTER_NAMES.toSet())
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_ENTRY_VALUES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_TITLE_STYLE_KEY
            title = "Preferred Title Style"
            entries = arrayOf("Romaji", "English", "Native")
            entryValues = arrayOf("romaji", "eng", "native")
            setDefaultValue(PREF_TITLE_STYLE_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SUB_KEY
            title = "Prefer subs or dubs?"
            entries = arrayOf("Subs", "Dubs")
            entryValues = arrayOf("sub", "dub")
            setDefaultValue(PREF_SUB_DEFAULT)
            summary = "%s"
        }.also(screen::addPreference)
    }

    private val SharedPreferences.subPref
        get() = getString(PREF_SUB_KEY, PREF_SUB_DEFAULT)!!

    private val SharedPreferences.apiUrl
        get() = getString(PREF_DOMAIN_KEY, PREF_DOMAIN_DEFAULT)!!

    private val SharedPreferences.siteUrl
        get() = getString(PREF_SITE_DOMAIN_KEY, PREF_SITE_DOMAIN_DEFAULT)!!

    private val SharedPreferences.titleStyle
        get() = getString(PREF_TITLE_STYLE_KEY, PREF_TITLE_STYLE_DEFAULT)!!

    private val SharedPreferences.quality
        get() = getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)!!

    private val SharedPreferences.prefServer
        get() = getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT)!!

    private val SharedPreferences.getHosters
        get() = getStringSet(PREF_HOSTER_KEY, PREF_HOSTER_DEFAULT)!!

    private val SharedPreferences.getAltHosters
        get() = getStringSet(PREF_ALT_HOSTER_KEY, ALT_HOSTER_NAMES.toSet())!!
}
