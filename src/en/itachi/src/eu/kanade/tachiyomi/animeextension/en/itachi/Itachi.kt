package eu.kanade.tachiyomi.animeextension.en.itachi

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.m3u8server.M3u8Integration
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.model.VideoThumbnails
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import uy.kohesive.injekt.injectLazy
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

@Source
abstract class Itachi :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true
    override val hasRelatedAnime = true

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    private val domainUrl: String
        get() = preferences.getString(PREF_DOMAIN_KEY, PREF_DOMAIN_DEFAULT) ?: PREF_DOMAIN_DEFAULT

    private val m3u8Integration by lazy { M3u8Integration(client) }

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    private val secureRandom by lazy { SecureRandom() }

    @Volatile
    private var megaPlayKey: ByteArray = DEFAULT_MEGAPLAY_KEY

    @Volatile
    private var megaPlayIv: ByteArray = DEFAULT_MEGAPLAY_IV

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$domainUrl/")

    override fun getAnimeUrl(anime: SAnime): String = resolveDomainUrl(anime.url)

    override fun getEpisodeUrl(episode: SEpisode): String = resolveDomainUrl(episode.url)

    private fun resolveDomainUrl(url: String): String {
        val base = domainUrl.trimEnd('/')
        return when {
            url.startsWith("http://") || url.startsWith("https://") -> url
            url.startsWith("/") -> "$base$url"
            else -> "$base/$url"
        }
    }

    private fun graphQLRequest(query: String, variables: GraphQLVariables): Request {
        val body = json.encodeToString(GraphQLRequest(query = query, variables = variables))
            .toRequestBody("application/json; charset=utf-8".toMediaType())
        return POST("https://graphql.anilist.co", headers, body)
    }

    // ============================== Popular / Latest ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(graphQLRequest(POPULAR_QUERY, GraphQLVariables(page = page))).execute().use(::parseSearchAnime)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis() / 1000
        val req = graphQLRequest(
            LATEST_QUERY,
            GraphQLVariables(
                page = page,
                airingAtGreater = now - 3600,
                airingAtLesser = now + 259200,
            ),
        )
        client.newCall(req).execute().use { response ->
            val anilistRes = response.parseAs<AnilistGraphQLResponse>()
            val schedule = anilistRes.data?.Page?.airingSchedules ?: emptyList()
            if (schedule.isEmpty()) {
                return@withContext AnimesPage(emptyList(), false)
            }

            val seen = mutableSetOf<Int>()
            val animeList = schedule.mapNotNull { entry ->
                val media = entry.media ?: return@mapNotNull null
                val mediaId = media.id ?: return@mapNotNull null
                if (!seen.add(mediaId)) return@mapNotNull null
                media.toSAnime()
            }
            AnimesPage(animeList, animeList.size == 24)
        }
    }

    // ============================== Search ==============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        var selectedSort = listOf("TRENDING_DESC")
        var selectedGenres: List<String>? = null
        var selectedFormats: List<String>? = null
        var selectedStatus: List<String>? = null
        var selectedSeason: String? = null
        var selectedYear: Int? = null

        filters.forEach { filter ->
            when (filter) {
                is SortFilter -> selectedSort = listOf(filter.toValue())

                is GenreFilter -> {
                    val genres = filter.getCheckedValues()
                    if (genres.isNotEmpty()) selectedGenres = genres
                }

                is FormatFilter -> {
                    val formats = filter.getCheckedValues()
                    if (formats.isNotEmpty()) selectedFormats = formats
                }

                is StatusFilter -> {
                    val value = filter.toValue()
                    if (value.isNotEmpty()) selectedStatus = listOf(value)
                }

                is SeasonFilter -> {
                    val value = filter.toValue()
                    if (value.isNotEmpty()) selectedSeason = value
                }

                is YearFilter -> {
                    val value = filter.state
                    if (value.isNotBlank()) selectedYear = value.toIntOrNull()
                }

                else -> {}
            }
        }

        val req = graphQLRequest(
            SEARCH_QUERY,
            GraphQLVariables(
                page = page,
                search = query.takeIf { it.isNotBlank() },
                sort = selectedSort,
                genres = selectedGenres,
                format = selectedFormats,
                status = selectedStatus,
                season = selectedSeason,
                seasonYear = selectedYear,
            ),
        )
        client.newCall(req).execute().use(::parseSearchAnime)
    }

    private fun parseSearchAnime(response: Response): AnimesPage {
        val anilistRes = response.parseAs<AnilistGraphQLResponse>()
        val pageInfo = anilistRes.data?.Page
        if (pageInfo == null || pageInfo.media.isEmpty()) {
            return AnimesPage(emptyList(), false)
        }

        val animeList = pageInfo.media.map { it.toSAnime() }
        return AnimesPage(animeList, pageInfo.pageInfo?.hasNextPage ?: (animeList.size == 24))
    }

    private fun AnilistMedia.toSAnime(): SAnime {
        val mediaTitle = title
        return SAnime.create().apply {
            url = "/anime/$id"
            val titleLang = preferences.getString(PREF_TITLE_LANG_KEY, "english") ?: "english"
            title = when (titleLang) {
                "romaji" -> mediaTitle?.romaji ?: mediaTitle?.english ?: mediaTitle?.native ?: "Unknown Title"
                "native" -> mediaTitle?.native ?: mediaTitle?.english ?: mediaTitle?.romaji ?: "Unknown Title"
                else -> mediaTitle?.english ?: mediaTitle?.romaji ?: mediaTitle?.native ?: "Unknown Title"
            }
            thumbnail_url = coverImage?.extraLarge ?: coverImage?.large
            description = this@toSAnime.description
            genre = genres?.joinToString() ?: ""
        }
    }

    // ===================== Anime Details & Episodes =============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = withContext(Dispatchers.IO) {
        val anilistId = anime.url.substringAfter("/anime/").toInt()
        val media = client.newCall(graphQLRequest(DETAILS_QUERY, GraphQLVariables(id = anilistId)))
            .execute().use { response ->
                if (!response.isSuccessful) throw Exception("Failed to fetch anime details")
                val anilistRes = response.parseAs<AnilistGraphQLResponse>()
                anilistRes.data?.Media ?: throw Exception("Anime not found on AniList")
            }

        val updatedAnime = if (fetchDetails) {
            SAnime.create().apply {
                url = anime.url
                val titleLang = preferences.getString(PREF_TITLE_LANG_KEY, "english") ?: "english"
                title = when (titleLang) {
                    "romaji" -> media.title?.romaji ?: media.title?.english ?: media.title?.native ?: "Unknown Title"
                    "native" -> media.title?.native ?: media.title?.english ?: media.title?.romaji ?: "Unknown Title"
                    else -> media.title?.english ?: media.title?.romaji ?: media.title?.native ?: "Unknown Title"
                }
                thumbnail_url = media.coverImage?.extraLarge ?: media.coverImage?.large
                genre = media.genres?.joinToString() ?: ""
                status = when (media.status) {
                    "FINISHED" -> SAnime.COMPLETED
                    "RELEASING" -> SAnime.ONGOING
                    "NOT_YET_RELEASED" -> SAnime.UNKNOWN
                    "CANCELLED" -> SAnime.CANCELLED
                    "HIATUS" -> SAnime.ON_HIATUS
                    else -> SAnime.UNKNOWN
                }
                author = media.studios?.nodes?.firstOrNull()?.name

                val scorePosition = preferences.getString(PREF_SCORE_POSITION_KEY, "top") ?: "top"
                val scoreVal = media.averageScore?.toDouble()?.let { it / 10.0 }
                description = buildDescription(media.description, scoreVal, scorePosition)
            }
        } else {
            null
        }

        val updatedEpisodes = if (fetchEpisodes) {
            val airedEps = media.nextAiringEpisode?.episode?.let { it - 1 } ?: media.episodes ?: 0
            val totalEps = if (airedEps > 0) airedEps else media.episodes ?: 0

            if (totalEps <= 0) {
                emptyList()
            } else {
                val showThumbnails = preferences.getBoolean(PREF_SHOW_THUMBNAILS_KEY, true)
                val streamingEps = media.streamingEpisodes ?: emptyList()
                val list = mutableListOf<SEpisode>()

                for (i in 1..totalEps) {
                    val streamEp = if (streamingEps.size == totalEps) {
                        streamingEps[i - 1]
                    } else {
                        streamingEps.find { ep ->
                            val title = ep.title?.lowercase() ?: ""
                            title.startsWith("episode $i ") ||
                                title.startsWith("episode $i:") ||
                                title.startsWith("episode $i -") ||
                                title == "episode $i" ||
                                title.contains("ep $i ") ||
                                title.contains("ep. $i ") ||
                                title.contains("episode ${"%02d".format(i)}")
                        }
                    }

                    list.add(
                        SEpisode.create().apply {
                            url = "/watch/$anilistId/$i"
                            val epTitle = streamEp?.title?.replace(Regex("(?i)^Episode $i\\s*-\\s*"), "")
                                ?.replace(Regex("(?i)^Episode $i\\s*:\\s*"), "")?.trim() ?: ""
                            name = if (epTitle.isNotBlank() && !epTitle.equals("Episode $i", ignoreCase = true)) {
                                "Episode $i: $epTitle"
                            } else {
                                "Episode $i"
                            }
                            episode_number = i.toFloat()
                            date_upload = 0L
                            preview_url = if (showThumbnails) streamEp?.thumbnail else null
                            scanlator = "Sub, Dub"
                        },
                    )
                }

                list.reversed()
            }
        } else {
            null
        }

        SAnimeUpdate(updatedAnime ?: anime, updatedEpisodes ?: episodes)
    }

    private fun formatScore(score: Double?): String? {
        if (score == null || score <= 0.0) return null
        val stars = buildString {
            val full = (score / 2.0).toInt().coerceIn(0, 5)
            repeat(full) { append("★") }
            repeat(5 - full) { append("☆") }
        }
        return "$stars ${"%.2f".format(score)}"
    }

    private fun buildDescription(raw: String?, score: Double?, position: String): String {
        val cleanRaw = raw?.replace(Regex("<[^>]+>"), "")?.trim() ?: ""
        val scoreStr = formatScore(score) ?: return cleanRaw
        return when (position) {
            "top" -> "$scoreStr\n\n$cleanRaw"
            "bottom" -> "$cleanRaw\n\n$scoreStr"
            else -> cleanRaw
        }
    }

    // ============================== Related Anime ==============================

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> = withContext(Dispatchers.IO) {
        val anilistId = anime.url.substringAfter("/anime/").toInt()
        val related = client.newCall(graphQLRequest(RELATIONS_QUERY, GraphQLVariables(id = anilistId)))
            .execute().use { response ->
                val anilistRes = response.parseAs<AnilistGraphQLResponse>()
                val edges = anilistRes.data?.Media?.relations?.edges ?: return@use emptyList()
                val seen = mutableSetOf<Int>()
                edges.mapNotNull { edge ->
                    val node = edge.node ?: return@mapNotNull null
                    if (node.type != "ANIME") return@mapNotNull null
                    val mediaId = node.id ?: return@mapNotNull null
                    if (!seen.add(mediaId)) return@mapNotNull null
                    node.toSAnime()
                }
            }
        if (related.isEmpty()) emptyList() else listOf(Related("Related", related))
    }

    // ============================== Video / Hoster List ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val parts = episode.url.trim('/').split("/")
        val anilistId = parts.getOrNull(1) ?: return emptyList()
        val episodeNumber = parts.getOrNull(2) ?: "1"
        return listOf(
            Hoster(hosterName = "Fast (MegaPlay)", hosterUrl = "fast|$anilistId|$episodeNumber"),
            Hoster(hosterName = "VidNest", hosterUrl = "vidnest|$anilistId|$episodeNumber"),
        )
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val urlPath = hoster.hosterUrl
        if (urlPath.isBlank()) return@withContext emptyList()

        val audioTypes = listOf("sub", "dub")
        val excludedServers = preferences.getStringSet(PREF_EXCLUDE_SERVERS_KEY, emptySet()) ?: emptySet()

        if (urlPath.startsWith("fast|") || urlPath.startsWith("vidnest|")) {
            val parts = urlPath.split("|")
            val hosterType = parts.getOrNull(0) ?: return@withContext emptyList()
            val anilistId = parts.getOrNull(1) ?: return@withContext emptyList()
            val episodeNumber = parts.getOrNull(2) ?: "1"

            val videos = audioTypes.parallelCatchingFlatMapBlocking { type ->
                val videoList = mutableListOf<Video>()
                try {
                    if (hosterType == "fast") {
                        videoList.addAll(extractMegaPlayVideos(anilistId, episodeNumber, type))
                    } else if (hosterType == "vidnest") {
                        videoList.addAll(extractVidNestVideos(anilistId, episodeNumber, type))
                    }
                } catch (_: Exception) {
                    // Ignore
                }
                videoList
            }
            return@withContext videos.filter { video ->
                !excludedServers.any { video.videoTitle.contains(it, ignoreCase = true) }
            }
        }
        emptyList()
    }

    private fun extractMegaPlayVideos(anilistId: String, episodeNumber: String, type: String): List<Video> {
        val resolvedUrl = "$MEGAPLAY_ORIGIN/stream/ani/$anilistId/$episodeNumber/$type"
        val reqHeaders = headersBuilder()
            .set("Referer", "$domainUrl/")
            .build()
        val pageHtml = client.newCall(GET(resolvedUrl, reqHeaders)).execute().use { response ->
            if (response.isSuccessful) response.body.string() else null
        } ?: return emptyList()

        val streamId = FILE_ID_REGEX.find(pageHtml)?.groupValues?.get(1)
            ?: DATA_ID_REGEX.find(pageHtml)?.groupValues?.get(1)
            ?: CID_REGEX.find(pageHtml)?.groupValues?.get(1)
            ?: return emptyList()

        val sourcesHeaders = headersBuilder()
            .set("Referer", resolvedUrl)
            .add("X-Requested-With", "XMLHttpRequest")
            .build()

        var sourcesJson: FastSourcesResponse? = null
        for (sourcesUrl in listOf(
            "$MEGAPLAY_ORIGIN/stream/getSources?id=$streamId&id=$streamId",
            "$MEGAPLAY_ORIGIN/stream/getSources?id=$streamId",
        )) {
            val candidate = runCatching {
                client.newCall(GET(sourcesUrl, sourcesHeaders)).execute().use { sourcesResponse ->
                    if (sourcesResponse.isSuccessful) sourcesResponse.parseAs<FastSourcesResponse>() else null
                }
            }.getOrNull()
            if (candidate != null && (!candidate.sources?.file.isNullOrBlank() || !candidate.enc.isNullOrBlank())) {
                sourcesJson = candidate
                break
            }
        }
        if (sourcesJson == null) return emptyList()

        val masterUrl = sourcesJson.sources?.file?.takeIf { it.startsWith("http") }
            ?: sourcesJson.enc?.let(::decryptMegaPlayWithFallback)?.let { decrypted ->
                runCatching {
                    json.parseToJsonElement(decrypted).jsonObject["file"]?.jsonPrimitive?.contentOrNull
                }.getOrNull()
            }?.takeIf { it.startsWith("http") }
            ?: return emptyList()

        val refHeaders = headersBuilder()
            .set("Referer", "$MEGAPLAY_ORIGIN/")
            .build()
        val tracks = sourcesJson.tracks
            ?.filter { it.kind == "captions" && !it.file.isNullOrBlank() && !it.label.isNullOrBlank() }
            ?.map { Track(it.file!!, it.label!!) }
            ?: emptyList()
        val thumbnailUrl = sourcesJson.tracks
            ?.firstOrNull { it.kind.equals("thumbnails", ignoreCase = true) && !it.file.isNullOrBlank() }
            ?.file

        val rawVideos = runCatching {
            playlistUtils.extractFromHls(
                masterUrl,
                referer = "$MEGAPLAY_ORIGIN/",
                videoNameGen = { quality -> "Fast (MegaPlay) - $quality (${type.uppercase()})" },
                subtitleList = tracks,
            )
        }.getOrElse {
            listOf(
                Video(
                    videoUrl = masterUrl,
                    videoTitle = "Fast (MegaPlay) - Auto (${type.uppercase()})",
                    headers = refHeaders,
                    subtitleTracks = tracks,
                ),
            )
        }.map { v ->
            Video(
                videoUrl = v.videoUrl,
                videoTitle = v.videoTitle,
                resolution = v.resolution,
                headers = refHeaders,
                subtitleTracks = v.subtitleTracks,
                audioTracks = v.audioTracks,
            )
        }

        val processedVideos = m3u8Integration.processVideoList(rawVideos)
        return if (!thumbnailUrl.isNullOrBlank()) {
            val internal = "$THUMBNAILS_PREFIX$thumbnailUrl\n$MEGAPLAY_ORIGIN/"
            processedVideos.map { it.copy(internalData = internal) }
        } else {
            processedVideos
        }
    }

    private fun extractVidNestVideos(anilistId: String, episodeNumber: String, type: String): List<Video> {
        val apiHeaders = headersBuilder()
            .set("Referer", "$VIDNEST_ORIGIN/")
            .set("Origin", VIDNEST_ORIGIN)
            .build()

        val candidateEndpoints = listOf(
            "$VIDNEST_API/hianime/anime/$anilistId/$episodeNumber/$type/hd-2" to "$MEGAPLAY_ORIGIN/",
            "$VIDNEST_API/hianime/anime/$anilistId/$episodeNumber/$type/hd-1" to "$MEGAPLAY_ORIGIN/",
            "$VIDNEST_API/animetsu/$anilistId/$episodeNumber/$type" to "https://embed.settlar.io/",
            "$VIDNEST_API/animegg/$anilistId/$episodeNumber/$type" to "https://www.animegg.org/",
        )

        for ((baseEndpoint, defaultReferer) in candidateEndpoints) {
            val resolved = runCatching {
                val nonce = generateNonce()
                val url = "$baseEndpoint?_n=${URLEncoder.encode(nonce, "UTF-8")}"
                val rawObj = client.newCall(GET(url, apiHeaders)).execute().use { resp ->
                    if (!resp.isSuccessful) return@runCatching null
                    json.parseToJsonElement(resp.body.string()).jsonObject
                } ?: return@runCatching null

                val dataObj = if (rawObj["v"]?.jsonPrimitive?.intOrNull == 2 &&
                    rawObj["d"] != null &&
                    rawObj["n"] != null
                ) {
                    val encData = rawObj["d"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
                    val encNonce = rawObj["n"]?.jsonPrimitive?.contentOrNull ?: return@runCatching null
                    json.parseToJsonElement(decryptVidNestPayload(encData, encNonce)).jsonObject
                } else {
                    rawObj
                }

                val sourceObj = dataObj["sources"]?.jsonArray?.firstOrNull()?.jsonObject ?: return@runCatching null
                val streamUrl = sourceObj["file"]?.jsonPrimitive?.contentOrNull
                    ?: sourceObj["url"]?.jsonPrimitive?.contentOrNull
                    ?: return@runCatching null
                if (!streamUrl.startsWith("http")) return@runCatching null

                val streamReferer = sourceObj["referer"]?.jsonPrimitive?.contentOrNull
                    ?.takeIf { it.startsWith("http") }
                    ?: defaultReferer

                val streamHeadersBuilder = headersBuilder().set("Referer", streamReferer)
                sourceObj["headers"]?.jsonObject?.forEach { (k, v) ->
                    val value = v.jsonPrimitive.contentOrNull
                    if (!value.isNullOrBlank()) streamHeadersBuilder.set(k, value)
                }
                val streamHeaders = streamHeadersBuilder.build()

                val trackList = parseVidNestTracks(dataObj)
                val thumbnailUrl = parseVidNestThumbnailUrl(dataObj)
                val mediaType = sourceObj["media"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val qualityHint = sourceObj["quality"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "Auto"

                val rawVideos = if (mediaType.equals("mp4", ignoreCase = true) ||
                    streamUrl.substringBefore("?").endsWith(".mp4", ignoreCase = true)
                ) {
                    listOf(
                        Video(
                            videoUrl = streamUrl,
                            videoTitle = "VidNest - $qualityHint (${type.uppercase()})",
                            resolution = RESOLUTION_REGEX.find(qualityHint)?.groupValues?.get(1)?.toIntOrNull(),
                            headers = streamHeaders,
                            subtitleTracks = trackList,
                        ),
                    )
                } else {
                    runCatching {
                        playlistUtils.extractFromHls(
                            playlistUrl = streamUrl,
                            referer = streamReferer,
                            masterHeaders = streamHeaders,
                            videoHeaders = streamHeaders,
                            videoNameGen = { quality -> "VidNest - $quality (${type.uppercase()})" },
                            subtitleList = trackList,
                        )
                    }.getOrElse {
                        listOf(
                            Video(
                                videoUrl = streamUrl,
                                videoTitle = "VidNest - $qualityHint (${type.uppercase()})",
                                resolution = RESOLUTION_REGEX.find(qualityHint)?.groupValues?.get(1)?.toIntOrNull(),
                                headers = streamHeaders,
                                subtitleTracks = trackList,
                            ),
                        )
                    }.map { v ->
                        Video(
                            videoUrl = v.videoUrl,
                            videoTitle = v.videoTitle,
                            resolution = v.resolution,
                            headers = streamHeaders,
                            subtitleTracks = v.subtitleTracks,
                            audioTracks = v.audioTracks,
                        )
                    }
                }

                val processedVideos = m3u8Integration.processVideoList(rawVideos)
                if (!thumbnailUrl.isNullOrBlank()) {
                    val internal = "$THUMBNAILS_PREFIX$thumbnailUrl\n$streamReferer"
                    processedVideos.map { it.copy(internalData = internal) }
                } else {
                    processedVideos
                }
            }.getOrNull()

            if (!resolved.isNullOrEmpty()) return resolved
        }

        return emptyList()
    }

    private fun parseVidNestTracks(root: JsonObject): List<Track> {
        val rawTracks = root["tracks"]?.jsonArray ?: root["subtitles"]?.jsonArray ?: return emptyList()
        return rawTracks.mapNotNull { elem ->
            val tObj = elem.jsonObject
            val kind = tObj["kind"]?.jsonPrimitive?.contentOrNull
            if (kind.equals("thumbnails", ignoreCase = true)) return@mapNotNull null
            val trackFile = tObj["file"]?.jsonPrimitive?.contentOrNull
                ?: tObj["url"]?.jsonPrimitive?.contentOrNull
                ?: return@mapNotNull null
            val trackLabel = tObj["label"]?.jsonPrimitive?.contentOrNull?.ifBlank { null }
                ?: tObj["lang"]?.jsonPrimitive?.contentOrNull?.ifBlank { null }
                ?: "English"
            Track(trackFile, trackLabel)
        }
    }

    private fun parseVidNestThumbnailUrl(root: JsonObject): String? {
        val rawTracks = root["tracks"]?.jsonArray ?: return null
        return rawTracks.firstNotNullOfOrNull { elem ->
            val tObj = elem.jsonObject
            val kind = tObj["kind"]?.jsonPrimitive?.contentOrNull
            if (!kind.equals("thumbnails", ignoreCase = true)) return@firstNotNullOfOrNull null
            tObj["file"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        }
    }

    private fun generateNonce(): String {
        val bytes = ByteArray(16)
        secureRandom.nextBytes(bytes)
        return Base64.encodeToString(bytes, Base64.NO_WRAP or Base64.URL_SAFE).trimEnd('=')
    }

    private fun decryptVidNestPayload(encData: String, encNonce: String): String {
        val keyBytes = MessageDigest.getInstance("SHA-256")
            .digest("$encNonce|$VIDNEST_SECRET".toByteArray(Charsets.UTF_8))
        val raw = decodeBase64Url(encData)
        val iv = raw.copyOfRange(0, 12)
        val cipherBytes = raw.copyOfRange(12, raw.size)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
        }
        return String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
    }

    private fun decryptMegaPlayWithFallback(enc: String): String? {
        runCatching { decryptMegaPlayEnc(enc, megaPlayKey, megaPlayIv) }.getOrNull()?.let { return it }
        refreshMegaPlayKeys()
        return runCatching { decryptMegaPlayEnc(enc, megaPlayKey, megaPlayIv) }.getOrNull()
    }

    private fun refreshMegaPlayKeys() = runCatching {
        val js = client.newCall(GET("$MEGAPLAY_ORIGIN/lib/newclient.min.js", headers)).execute()
            .use { it.body.string() }
        MEGAPLAY_KEY_REGEX.find(js)?.let { m ->
            val literal = m.groupValues[1].ifEmpty { m.groupValues[2] }
            if (literal.isNotBlank()) megaPlayKey = literal.toByteArray(Charsets.UTF_8).copyOf(32)
        }
        MEGAPLAY_IV_REGEX.find(js)?.let { m ->
            val literal = m.groupValues[1].ifEmpty { m.groupValues[2] }
            val bytes = literal.toByteArray(Charsets.UTF_8)
            if (bytes.size == 16) megaPlayIv = bytes
        }
    }.let { }

    private fun decryptMegaPlayEnc(enc: String, key: ByteArray, iv: ByteArray): String {
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding").apply {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        }
        return String(cipher.doFinal(decodeBase64Url(enc)), Charsets.UTF_8)
    }

    private fun decodeBase64Url(input: String): ByteArray {
        val clean = input.replace("-", "+").replace("_", "/")
        val pad = (4 - (clean.length % 4)) % 4
        return Base64.decode(clean + "=".repeat(pad), Base64.DEFAULT)
    }

    // ============================== Video Thumbnails ==============================

    override suspend fun fetchVideoThumbnails(video: Video): VideoThumbnails? = withContext(Dispatchers.IO) {
        val internal = video.internalData
        if (!internal.startsWith(THUMBNAILS_PREFIX)) return@withContext null
        val payload = internal.removePrefix(THUMBNAILS_PREFIX)
        val vttUrl = payload.substringBefore('\n').toHttpUrlOrNull() ?: return@withContext null
        val referer = payload.substringAfter('\n', "https://megaplay.buzz/")
        val vttHeaders = headersBuilder().set("Referer", referer).build()
        client.get(vttUrl, vttHeaders).use { VideoThumbnails.fromVtt(it) }
    }

    // ============================== Video Sorting ==============================

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, "1080p") ?: "1080p"
        val audioType = preferences.getString(PREF_TYPE_KEY, "sub") ?: "sub"
        return this.sortedWith(
            compareByDescending<Video> { it.videoTitle.contains("(${audioType.uppercase()})") }
                .thenByDescending { it.videoTitle.contains(quality, ignoreCase = true) }
                .thenByDescending {
                    it.resolution ?: RESOLUTION_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                },
        )
    }

    // ============================== Preferences ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_DOMAIN_KEY,
            title = "Preferred Domain",
            entries = listOf("itachi.tv"),
            entryValues = listOf("https://itachi.tv"),
            default = PREF_DOMAIN_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_TITLE_LANG_KEY,
            title = "Preferred Title Language",
            entries = listOf("English", "Romaji/Japanese", "Native"),
            entryValues = listOf("english", "romaji", "native"),
            default = "english",
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_TYPE_KEY,
            title = "Preferred Audio Type",
            entries = listOf("Subbed", "Dubbed"),
            entryValues = listOf("sub", "dub"),
            default = "sub",
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred Quality",
            entries = listOf("1080p", "720p", "480p", "360p"),
            entryValues = listOf("1080p", "720p", "480p", "360p"),
            default = "1080p",
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_SCORE_POSITION_KEY,
            title = "Score Display Position",
            entries = listOf("Top", "Bottom", "Disabled"),
            entryValues = listOf("top", "bottom", "disabled"),
            default = "top",
            summary = "%s",
        )
        screen.addSetPreference(
            key = PREF_EXCLUDE_SERVERS_KEY,
            default = emptySet(),
            title = "Exclude Servers",
            summary = "Select servers to exclude from the video list",
            entries = listOf("Fast", "VidNest"),
            entryValues = listOf("Fast", "VidNest"),
        )
        screen.addSwitchPreference(
            key = PREF_SHOW_THUMBNAILS_KEY,
            title = "Show episode thumbnails",
            summary = "Fetch and display images in the episode list.",
            default = true,
        )
    }

    // ============================== Filters ==============================

    open class UriPartFilter(displayName: String, private val vals: Array<Pair<String, String>>) : AnimeFilter.Select<String>(displayName, vals.map { it.first }.toTypedArray()) {
        fun toValue() = vals[state].second
    }

    private class CheckBoxVal(name: String, state: Boolean = false) : AnimeFilter.CheckBox(name, state)

    open class CheckBoxFilterList(name: String, val vals: Array<Pair<String, String>>) : AnimeFilter.Group<AnimeFilter.CheckBox>(name, vals.map { CheckBoxVal(it.first, false) }) {
        fun getCheckedValues(): List<String> = state.mapIndexedNotNull { index, checkbox ->
            if (checkbox.state) vals[index].second else null
        }
    }

    class GenreFilter : CheckBoxFilterList("Genres", GENRES)
    class FormatFilter : CheckBoxFilterList("Formats", FORMATS)
    class StatusFilter : UriPartFilter("Status", STATUSES)
    class SeasonFilter : UriPartFilter("Seasons", SEASONS)
    class SortFilter : UriPartFilter("Sort By", SORT_BY)
    class YearFilter : AnimeFilter.Text("Year")

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SortFilter(),
        AnimeFilter.Separator(),
        GenreFilter(),
        AnimeFilter.Separator(),
        FormatFilter(),
        AnimeFilter.Separator(),
        StatusFilter(),
        AnimeFilter.Separator(),
        SeasonFilter(),
        AnimeFilter.Separator(),
        YearFilter(),
    )

    companion object {
        private const val PREF_DOMAIN_KEY = "pref_domain"
        private const val PREF_DOMAIN_DEFAULT = "https://itachi.tv"
        private const val PREF_TITLE_LANG_KEY = "preferred_title_lang"
        private const val PREF_TYPE_KEY = "preferred_type"
        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_SCORE_POSITION_KEY = "pref_score_position"
        private const val PREF_EXCLUDE_SERVERS_KEY = "exclude_servers"
        private const val PREF_SHOW_THUMBNAILS_KEY = "pref_show_thumbnails"
        private const val THUMBNAILS_PREFIX = "thumbs:"
        private const val MEGAPLAY_ORIGIN = "https://megaplay.buzz"
        private const val VIDNEST_ORIGIN = "https://vidnest.org"
        private const val VIDNEST_API = "https://promox.vidnest.fun"
        private const val VIDNEST_SECRET = "K3p8vQ2mX9rL5wZ0fN7bG1sH4tJ6dC9_y8S3wM1nQ5pL2"

        private val DEFAULT_MEGAPLAY_KEY: ByteArray = "i?LMTAx0Q6,:}50U".toByteArray(Charsets.UTF_8).copyOf(32)
        private val DEFAULT_MEGAPLAY_IV: ByteArray = "W0;27ToaUpl_P%'c".toByteArray(Charsets.UTF_8).copyOf(16)

        private val FILE_ID_REGEX = Regex("""<title>File (\d+)""")
        private val DATA_ID_REGEX = Regex("""data-id=["'](\d+)["']""")
        private val CID_REGEX = Regex(""""cid"\s*:\s*"?(\d+)""")
        private val RESOLUTION_REGEX = Regex("""(\d+)p""")
        private val MEGAPLAY_KEY_REGEX = Regex("""\[\s*["']trustAesKey["']\s*,\s*["']TRUST_AES_KEY["']\s*]\s*,\s*(?:"([^"]*)"|'([^']*)')""")
        private val MEGAPLAY_IV_REGEX = Regex("""\[\s*["']trustAesIv["']\s*,\s*["']TRUST_AES_IV["']\s*]\s*,\s*(?:"([^"]*)"|'([^']*)')""")

        private val POPULAR_QUERY = """
            query(${"$"}page: Int) {
              Page(page: ${"$"}page, perPage: 24) {
                pageInfo {
                  hasNextPage
                }
                media(sort: [TRENDING_DESC], type: ANIME, isAdult: false) {
                  id
                  title { english romaji native }
                  coverImage { large extraLarge }
                  description(asHtml: false)
                  genres
                }
              }
            }
        """.trimIndent()

        private val LATEST_QUERY = """
            query(${"$"}page: Int, ${"$"}airingAtGreater: Int, ${"$"}airingAtLesser: Int) {
              Page(page: ${"$"}page, perPage: 24) {
                airingSchedules(airingAt_greater: ${"$"}airingAtGreater, airingAt_lesser: ${"$"}airingAtLesser, sort: TIME_DESC) {
                  media {
                    id
                    title { english romaji native }
                    coverImage { large extraLarge }
                    description(asHtml: false)
                    genres
                  }
                }
              }
            }
        """.trimIndent()

        private val SEARCH_QUERY = """
            query(${"$"}page: Int, ${"$"}search: String, ${"$"}sort: [MediaSort], ${"$"}genres: [String], ${"$"}format: [MediaFormat], ${"$"}status: [MediaStatus], ${"$"}season: MediaSeason, ${"$"}seasonYear: Int) {
              Page(page: ${"$"}page, perPage: 24) {
                pageInfo {
                  hasNextPage
                }
                media(search: ${"$"}search, sort: ${"$"}sort, genre_in: ${"$"}genres, format_in: ${"$"}format, status_in: ${"$"}status, season: ${"$"}season, seasonYear: ${"$"}seasonYear, type: ANIME, isAdult: false) {
                  id
                  title { english romaji native }
                  coverImage { large extraLarge }
                  description(asHtml: false)
                  genres
                }
              }
            }
        """.trimIndent()

        private val DETAILS_QUERY = """
            query(${"$"}id: Int) {
              Media(id: ${"$"}id, type: ANIME) {
                id
                idMal
                title { english romaji native }
                coverImage { large extraLarge }
                bannerImage
                description(asHtml: false)
                status
                genres
                averageScore
                episodes
                format
                source
                studios(isMain: true) {
                  nodes {
                    name
                  }
                }
                nextAiringEpisode {
                  episode
                  airingAt
                }
                streamingEpisodes {
                  title
                  thumbnail
                  url
                }
              }
            }
        """.trimIndent()

        private val RELATIONS_QUERY = """
            query(${"$"}id: Int) {
              Media(id: ${"$"}id, type: ANIME) {
                relations {
                  edges {
                    relationType
                    node {
                      id
                      type
                      title { english romaji native }
                      coverImage { large extraLarge }
                      description(asHtml: false)
                      genres
                    }
                  }
                }
              }
            }
        """.trimIndent()

        private val GENRES = arrayOf(
            Pair("Action", "Action"),
            Pair("Adventure", "Adventure"),
            Pair("Comedy", "Comedy"),
            Pair("Drama", "Drama"),
            Pair("Ecchi", "Ecchi"),
            Pair("Fantasy", "Fantasy"),
            Pair("Horror", "Horror"),
            Pair("Mahou Shoujo", "Mahou Shoujo"),
            Pair("Mecha", "Mecha"),
            Pair("Music", "Music"),
            Pair("Mystery", "Mystery"),
            Pair("Psychological", "Psychological"),
            Pair("Romance", "Romance"),
            Pair("Sci-Fi", "Sci-Fi"),
            Pair("Slice of Life", "Slice of Life"),
            Pair("Sports", "Sports"),
            Pair("Supernatural", "Supernatural"),
            Pair("Thriller", "Thriller"),
        )

        private val FORMATS = arrayOf(
            Pair("TV", "TV"),
            Pair("TV Short", "TV_SHORT"),
            Pair("Movie", "MOVIE"),
            Pair("Special", "SPECIAL"),
            Pair("OVA", "OVA"),
            Pair("ONA", "ONA"),
            Pair("Music", "MUSIC"),
        )

        private val STATUSES = arrayOf(
            Pair("Any", ""),
            Pair("Finished", "FINISHED"),
            Pair("Airing", "RELEASING"),
            Pair("Upcoming", "NOT_YET_RELEASED"),
            Pair("Cancelled", "CANCELLED"),
            Pair("Hiatus", "HIATUS"),
        )

        private val SEASONS = arrayOf(
            Pair("Any", ""),
            Pair("Winter", "WINTER"),
            Pair("Spring", "SPRING"),
            Pair("Summer", "SUMMER"),
            Pair("Fall", "FALL"),
        )

        private val SORT_BY = arrayOf(
            Pair("Trending", "TRENDING_DESC"),
            Pair("Popularity", "POPULARITY_DESC"),
            Pair("Score", "SCORE_DESC"),
            Pair("Search Match", "SEARCH_MATCH"),
            Pair("Start Date", "START_DATE_DESC"),
        )
    }
}

@Serializable
data class GraphQLRequest(
    val query: String? = null,
    val variables: GraphQLVariables? = null,
)

@Serializable
data class GraphQLVariables(
    val page: Int? = null,
    val search: String? = null,
    val sort: List<String>? = null,
    val genres: List<String>? = null,
    val format: List<String>? = null,
    val status: List<String>? = null,
    val season: String? = null,
    val seasonYear: Int? = null,
    val id: Int? = null,
    val airingAtGreater: Long? = null,
    val airingAtLesser: Long? = null,
)

@Serializable
data class AnilistGraphQLResponse(
    val data: AnilistData? = null,
)

@Serializable
data class AnilistData(
    val Page: AnilistPage? = null,
    val Media: AnilistMedia? = null,
)

@Serializable
data class AnilistPage(
    val pageInfo: AnilistPageInfo? = null,
    val media: List<AnilistMedia> = emptyList(),
    val airingSchedules: List<AnilistAiringSchedule> = emptyList(),
)

@Serializable
data class AnilistPageInfo(
    val hasNextPage: Boolean? = null,
)

@Serializable
data class AnilistAiringSchedule(
    val media: AnilistMedia? = null,
)

@Serializable
data class AnilistMedia(
    val id: Int? = null,
    val idMal: Int? = null,
    val type: String? = null,
    val title: AnilistTitle? = null,
    val coverImage: AnilistCoverImage? = null,
    val bannerImage: String? = null,
    val description: String? = null,
    val status: String? = null,
    val genres: List<String> = emptyList(),
    val averageScore: Int? = null,
    val episodes: Int? = null,
    val format: String? = null,
    val source: String? = null,
    val studios: AnilistStudios? = null,
    val nextAiringEpisode: AnilistNextAiringEpisode? = null,
    val streamingEpisodes: List<AnilistStreamingEpisode> = emptyList(),
    val relations: AnilistRelations? = null,
)

@Serializable
data class AnilistRelations(
    val edges: List<AnilistRelationEdge> = emptyList(),
)

@Serializable
data class AnilistRelationEdge(
    val relationType: String? = null,
    val node: AnilistMedia? = null,
)

@Serializable
data class AnilistTitle(
    val english: String? = null,
    val romaji: String? = null,
    val native: String? = null,
)

@Serializable
data class AnilistCoverImage(
    val large: String? = null,
    val extraLarge: String? = null,
)

@Serializable
data class AnilistStudios(
    val nodes: List<AnilistStudioNode> = emptyList(),
)

@Serializable
data class AnilistStudioNode(
    val name: String? = null,
)

@Serializable
data class AnilistNextAiringEpisode(
    val episode: Int? = null,
)

@Serializable
data class AnilistStreamingEpisode(
    val title: String? = null,
    val thumbnail: String? = null,
    val url: String? = null,
)

@Serializable
data class FastSourcesResponse(
    val sources: FastSourceFile? = null,
    val tracks: List<FastTrack>? = null,
    val enc: String? = null,
)

@Serializable
data class FastSourceFile(
    val file: String? = null,
)

@Serializable
data class FastTrack(
    val file: String? = null,
    val label: String? = null,
    val kind: String? = null,
)
