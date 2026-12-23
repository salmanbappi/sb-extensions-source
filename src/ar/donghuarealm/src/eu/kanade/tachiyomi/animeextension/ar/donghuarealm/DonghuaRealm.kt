package eu.kanade.tachiyomi.animeextension.ar.donghuarealm

import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.byseextractor.ByseExtractor
import eu.kanade.tachiyomi.lib.filemoonextractor.FilemoonExtractor
import eu.kanade.tachiyomi.lib.googledriveextractor.GoogleDriveExtractor
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.lib.universalextractor.UniversalExtractor
import eu.kanade.tachiyomi.network.GET
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.parseAs
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone

@Source
abstract class DonghuaRealm : AniSource() {

    override val supportsLatest = true

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", USER_AGENT)
        .set("Accept", "application/json")
        .set("Referer", "$baseUrl/")
        .set("Origin", baseUrl)
        .set("x-trpc-source", "client")

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val byseExtractor by lazy { ByseExtractor(client, playlistUtils) }
    private val filemoonExtractor by lazy { FilemoonExtractor(client) }
    private val googleDriveExtractor by lazy { GoogleDriveExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val input = buildJsonObject {
            put("json", buildJsonObject { put("limit", 100) })
        }.toString()
        val series = trpcGet<List<SeriesDto>>("series.popular", input)
        return AnimesPage(series.map(::seriesToSAnime), false)
    }

    // ============================== Latest ================================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val input = buildJsonObject {
            put("json", buildJsonObject { put("limit", 100) })
        }.toString()
        val series = trpcGet<List<SeriesDto>>("series.latest", input)
        return AnimesPage(series.map(::seriesToSAnime), false)
    }

    // ============================== Search ================================
    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        if (query.isNotBlank()) {
            val input = buildJsonObject {
                put("json", buildJsonObject { put("query", query.trim()) })
            }.toString()
            val results = trpcGet<List<SearchItemDto>>("globalSearch.search", input)
            return AnimesPage(results.map(::searchItemToSAnime), false)
        }

        val typeFilter = filters.filterIsInstance<TypeFilter>().firstOrNull()?.toUriPart() ?: "all"
        val genreSlug = filters.filterIsInstance<GenreFilter>().firstOrNull()?.toUriPart().orEmpty()

        if (typeFilter == "movie") {
            val movies = trpcGet<List<MovieDto>>("movies.list", EMPTY_TRPC_INPUT)
            return AnimesPage(movies.map(::movieToSAnime), false)
        }

        val series = if (genreSlug.isNotBlank()) {
            val input = buildJsonObject {
                put("json", buildJsonObject { put("genreSlug", genreSlug) })
            }.toString()
            trpcGet<List<SeriesDto>>("series.listByGenre", input)
        } else {
            trpcGet<List<SeriesDto>>("series.list", EMPTY_TRPC_INPUT)
        }

        val items = series.map(::seriesToSAnime).toMutableList()
        if (typeFilter == "all" && genreSlug.isBlank()) {
            runCatching { trpcGet<List<MovieDto>>("movies.list", EMPTY_TRPC_INPUT) }
                .getOrNull()
                ?.map(::movieToSAnime)
                ?.let(items::addAll)
        }

        return AnimesPage(items, false)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        TypeFilter(),
        GenreFilter(),
    )

    // ===================== Anime Details & Episodes =======================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)

        val cleanPath = anime.url.substringBefore("?").removePrefix(baseUrl)
        return if (cleanPath.startsWith("/movie/")) {
            val slug = cleanPath.removePrefix("/movie/").trim('/')
            val input = buildJsonObject {
                put("json", buildJsonObject { put("slug", slug) })
            }.toString()
            val movie = trpcGet<MovieDto>("movies.getBySlug", input)
            val updatedAnime = if (fetchDetails) movieDetailsToSAnime(movie) else anime
            val updatedEpisodes = if (fetchEpisodes) {
                listOf(
                    SEpisode.create().apply {
                        url = "/movie/$slug"
                        name = "الفيلم"
                        episode_number = 1f
                        date_upload = parseIsoDate(movie.updatedAt ?: movie.createdAt)
                    },
                )
            } else {
                episodes
            }
            SAnimeUpdate(updatedAnime, updatedEpisodes)
        } else {
            val slug = cleanPath.removePrefix("/series/").trim('/')
            val input = buildJsonObject {
                put("json", buildJsonObject { put("slug", slug) })
            }.toString()
            val series = trpcGet<SeriesDto>("series.getBySlug", input)
            val updatedAnime = if (fetchDetails) seriesDetailsToSAnime(series) else anime
            val updatedEpisodes = if (fetchEpisodes) {
                val epInput = buildJsonObject {
                    put("json", buildJsonObject { put("seriesId", series.id) })
                }.toString()
                val epList = trpcGet<List<EpisodeSummaryDto>>("episodes.listBySeries", epInput)
                epList
                    .sortedByDescending { it.sortOrder?.toFloat() ?: it.episodeNumber.toFloatOrNull() ?: 0f }
                    .map { ep ->
                        SEpisode.create().apply {
                            val num = ep.episodeNumber.ifBlank { ep.sortOrder?.toString() ?: "0" }
                            val encodedNum = URLEncoder.encode(num, "UTF-8")
                            url = "/watch/$slug/$encodedNum?seriesId=${ep.seriesId}&epId=${ep.id}&epNum=$encodedNum"
                            name = buildString {
                                append("الحلقة $num")
                                if (!ep.title.isNullOrBlank()) append(" - ${ep.title.trim()}")
                                if (ep.vipExclusive == true) append(" [VIP]")
                            }
                            episode_number = num.toFloatOrNull() ?: ep.sortOrder?.toFloat() ?: 0f
                            date_upload = parseIsoDate(ep.createdAt ?: ep.updatedAt)
                        }
                    }
            } else {
                episodes
            }
            SAnimeUpdate(updatedAnime, updatedEpisodes)
        }
    }

    // ========================= Hosters & Videos ===========================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val rawUrl = episode.url.removePrefix(baseUrl)
        if (rawUrl.startsWith("/movie/")) {
            val slug = rawUrl.removePrefix("/movie/").substringBefore("?").trim('/')
            val input = buildJsonObject {
                put("json", buildJsonObject { put("slug", slug) })
            }.toString()
            val movie = trpcGet<MovieDto>("movies.getBySlug", input)
            return buildHosters(
                videoUrl = movie.videoUrl,
                videoUrl2 = movie.videoUrl2,
                videoUrl3 = movie.videoUrl3,
                filemoonUrl = movie.filemoonUrl,
                earnvidsUrl = movie.earnvidsUrl,
                downloadUrl4k = movie.downloadUrl4k,
                downloadUrl1080p = movie.downloadUrl1080p,
                downloadUrl720p = movie.downloadUrl720p,
                downloadUrl480p = movie.downloadUrl480p,
                softsubQuality = movie.softsubQuality,
                hardsubQuality = movie.hardsubQuality,
                subtitles = emptyList(),
            )
        }

        val fullUrl = "$baseUrl$rawUrl".toHttpUrl()
        val episodeNumber = fullUrl.queryParameter("epNum")?.takeIf { it.isNotBlank() }
            ?: fullUrl.pathSegments.lastOrNull()?.takeIf { it.isNotBlank() }
            ?: error("تعذر تحديد رقم الحلقة")
        val seriesId = fullUrl.queryParameter("seriesId")?.toIntOrNull()
            ?: run {
                val slug = fullUrl.pathSegments.getOrNull(1) ?: error("تعذر تحديد معرّف المسلسل")
                val seriesInput = buildJsonObject {
                    put("json", buildJsonObject { put("slug", slug) })
                }.toString()
                trpcGet<SeriesDto>("series.getBySlug", seriesInput).id
            }

        val detailInput = buildJsonObject {
            put(
                "json",
                buildJsonObject {
                    put("seriesId", seriesId)
                    put("episodeNumber", episodeNumber)
                },
            )
        }.toString()
        val detail = trpcGet<EpisodeDetailDto>("episodes.getByNumber", detailInput)

        val epId = fullUrl.queryParameter("epId")?.toIntOrNull() ?: detail.id
        val subtitles = if (epId > 0) {
            runCatching {
                val subInput = buildJsonObject {
                    put("json", buildJsonObject { put("episodeId", epId) })
                }.toString()
                trpcGet<List<SubtitleDto>>("subtitles.listByEpisode", subInput)
                    .mapNotNull { sub ->
                        val subUrl = sub.url?.takeIf { it.isNotBlank() }
                            ?: sub.fileUrl?.takeIf { it.isNotBlank() }
                            ?: return@mapNotNull null
                        Track(
                            url = absoluteUrl(subUrl),
                            lang = sub.label?.ifBlank { null } ?: sub.language?.ifBlank { null } ?: "Arabic",
                        )
                    }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val hosters = buildHosters(
            videoUrl = detail.videoUrl,
            videoUrl2 = detail.videoUrl2,
            videoUrl3 = detail.videoUrl3,
            filemoonUrl = detail.filemoonUrl,
            earnvidsUrl = detail.earnvidsUrl,
            downloadUrl4k = detail.downloadUrl4k,
            downloadUrl1080p = detail.downloadUrl1080p,
            downloadUrl720p = detail.downloadUrl720p,
            downloadUrl480p = detail.downloadUrl480p,
            softsubQuality = detail.softsubQuality,
            hardsubQuality = detail.hardsubQuality,
            subtitles = subtitles,
        )

        if (hosters.isEmpty() && detail.isStillExclusive == true) {
            throw Exception("هذه الحلقة حصرية لمشتركي VIP حالياً")
        }

        return hosters
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val url = hoster.hosterUrl.trim()
        if (url.isBlank()) return emptyList()
        val name = hoster.hosterName.ifBlank { "Donghua Realm" }
        val subtitleTracks = parseSubtitles(hoster.internalData)

        if (isDirectVideoUrl(url)) {
            val mediaHeaders = Headers.Builder()
                .set("User-Agent", USER_AGENT)
                .set("Referer", "$baseUrl/")
                .build()
            return listOf(
                Video(
                    videoUrl = url,
                    videoTitle = name,
                    headers = mediaHeaders,
                    subtitleTracks = subtitleTracks,
                ),
            )
        }

        if (url.contains("drive.google.com", ignoreCase = true)) {
            val fileId = extractGoogleDriveId(url)
            if (fileId != null) {
                return runCatching {
                    googleDriveExtractor.videosFromUrl(fileId, name)
                }.getOrDefault(emptyList())
            }
        }

        if (url.contains("byse", ignoreCase = true)) {
            return runCatching {
                byseExtractor.videosFromUrl(url, "$name - ")
            }.getOrDefault(emptyList())
        }

        if (url.contains("filemoon", ignoreCase = true)) {
            return runCatching {
                filemoonExtractor.videosFromUrl(url, "$name - ", headers)
            }.getOrDefault(emptyList())
        }

        return runCatching {
            universalExtractor.videosFromUrl(url, headers, prefix = "$name - ")
        }.getOrDefault(emptyList())
    }

    // ============================== Helpers ===============================
    private fun buildHosters(
        videoUrl: String?,
        videoUrl2: String?,
        videoUrl3: String?,
        filemoonUrl: String?,
        earnvidsUrl: String?,
        downloadUrl4k: String?,
        downloadUrl1080p: String?,
        downloadUrl720p: String?,
        downloadUrl480p: String?,
        softsubQuality: String?,
        hardsubQuality: String?,
        subtitles: List<Track>,
    ): List<Hoster> {
        val seen = mutableSetOf<String>()
        val hosters = mutableListOf<Hoster>()
        val serializedSubs = serializeSubtitles(subtitles)

        fun addCandidate(raw: String?, label: String) {
            val clean = raw?.trim()?.takeIf { it.startsWith("http://") || it.startsWith("https://") } ?: return
            if (!seen.add(clean)) return
            val directVideos = if (isDirectVideoUrl(clean)) {
                val mediaHeaders = Headers.Builder()
                    .set("User-Agent", USER_AGENT)
                    .set("Referer", "$baseUrl/")
                    .build()
                listOf(
                    Video(
                        videoUrl = clean,
                        videoTitle = label,
                        headers = mediaHeaders,
                        subtitleTracks = subtitles,
                    ),
                )
            } else {
                null
            }
            hosters.add(
                Hoster(
                    hosterUrl = clean,
                    hosterName = label,
                    videoList = directVideos,
                    internalData = serializedSubs,
                    lazy = false,
                ),
            )
        }

        val softLabel = buildString {
            append("Server 1 - SoftSub")
            if (!softsubQuality.isNullOrBlank()) append(" ($softsubQuality)")
        }
        val hardLabel = buildString {
            append("Server 2 - HardSub")
            if (!hardsubQuality.isNullOrBlank()) append(" ($hardsubQuality)")
        }

        addCandidate(videoUrl, softLabel)
        addCandidate(videoUrl2, hardLabel)
        addCandidate(videoUrl3, "Server 3")
        addCandidate(filemoonUrl, "Byse / Filemoon")
        addCandidate(earnvidsUrl, "EarnVids")
        addCandidate(downloadUrl4k, "Download 4K")
        addCandidate(downloadUrl1080p, "Download 1080p")
        addCandidate(downloadUrl720p, "Download 720p")
        addCandidate(downloadUrl480p, "Download 480p")

        return hosters
    }

    private fun isDirectVideoUrl(url: String): Boolean {
        val lower = url.substringBefore("?").substringBefore("#").lowercase(Locale.ROOT)
        return lower.contains("gofile.io/download/direct/") ||
            lower.endsWith(".mkv") ||
            lower.endsWith(".mp4") ||
            lower.endsWith(".webm") ||
            lower.endsWith(".m3u8")
    }

    private fun extractGoogleDriveId(url: String): String? {
        val fileMatch = GDRIVE_FILE_REGEX.find(url)
        if (fileMatch != null) return fileMatch.groupValues[1]
        return runCatching { url.toHttpUrl().queryParameter("id") }.getOrNull()
            ?.takeIf { it.isNotBlank() }
    }

    private inline fun <reified T> trpcGet(procedure: String, inputJson: String? = null): T {
        val url = if (inputJson != null) {
            val encoded = URLEncoder.encode(inputJson, "UTF-8")
            "$baseUrl/api/trpc/$procedure?input=$encoded"
        } else {
            "$baseUrl/api/trpc/$procedure"
        }
        val response = client.newCall(GET(url, headers)).execute()
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            throw Exception("HTTP $code from $procedure")
        }
        return response.parseAs<TrpcResponse<T>>().result.data.json
    }

    private fun seriesToSAnime(s: SeriesDto): SAnime = SAnime.create().apply {
        url = "/series/${s.slug}"
        title = s.title.ifBlank { s.titleEn.orEmpty() }
        thumbnail_url = s.image?.takeIf { it.isNotBlank() } ?: s.bannerImage
        status = parseStatus(s.status)
        fetch_type = FetchType.Episodes
    }

    private fun seriesDetailsToSAnime(s: SeriesDto): SAnime = seriesToSAnime(s).apply {
        genre = s.genres?.mapNotNull { it.name.ifBlank { it.nameEn } }?.joinToString(", ")
        description = buildDescription(
            synopsis = s.description,
            titleEn = s.titleEn,
            year = s.year,
            quality = s.quality,
            rating = s.rating,
            totalEpisodes = s.totalEpisodes,
            views = s.views,
        )
    }

    private fun movieToSAnime(m: MovieDto): SAnime = SAnime.create().apply {
        url = "/movie/${m.slug}"
        title = m.title.ifBlank { m.titleEn.orEmpty() }
        thumbnail_url = m.image?.takeIf { it.isNotBlank() } ?: m.bannerImage
        status = SAnime.COMPLETED
        fetch_type = FetchType.Episodes
    }

    private fun movieDetailsToSAnime(m: MovieDto): SAnime = movieToSAnime(m).apply {
        genre = m.genres?.mapNotNull { it.name.ifBlank { it.nameEn } }?.joinToString(", ")
        description = buildDescription(
            synopsis = m.description,
            titleEn = m.titleEn,
            year = m.year,
            quality = m.quality,
            rating = m.rating,
            duration = m.duration,
            views = m.views,
        )
    }

    private fun searchItemToSAnime(item: SearchItemDto): SAnime = SAnime.create().apply {
        url = if (item.type.equals("movie", ignoreCase = true)) {
            "/movie/${item.slug}"
        } else {
            "/series/${item.slug}"
        }
        title = item.title.ifBlank { item.titleEn.orEmpty() }
        thumbnail_url = item.image?.takeIf { it.isNotBlank() }
        status = if (item.type.equals("movie", ignoreCase = true)) {
            SAnime.COMPLETED
        } else {
            parseStatus(item.status)
        }
        fetch_type = FetchType.Episodes
    }

    private fun buildDescription(
        synopsis: String?,
        titleEn: String? = null,
        year: Int? = null,
        quality: String? = null,
        rating: String? = null,
        totalEpisodes: Int? = null,
        duration: Int? = null,
        views: Int? = null,
    ): String = buildString {
        if (!synopsis.isNullOrBlank()) {
            append(synopsis.trim())
            append("\n\n")
        }
        if (!titleEn.isNullOrBlank()) append("English: ${titleEn.trim()}\n")
        if (year != null && year > 0) append("Year: $year\n")
        if (!quality.isNullOrBlank()) append("Quality: $quality\n")
        val ratingNum = rating?.toDoubleOrNull()
        if (ratingNum != null && ratingNum > 0.0) append("Rating: $ratingNum\n")
        if (totalEpisodes != null && totalEpisodes > 0) append("Episodes: $totalEpisodes\n")
        if (duration != null && duration > 0) append("Duration: ${duration}m\n")
        if (views != null && views > 0) append("Views: $views")
    }.trim()

    private fun parseStatus(status: String?): Int = when (status?.lowercase(Locale.ROOT)) {
        "ongoing", "airing" -> SAnime.ONGOING
        "completed", "finished" -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    private fun parseIsoDate(iso: String?): Long {
        if (iso.isNullOrBlank()) return 0L
        return runCatching {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            fmt.parse(iso)?.time ?: 0L
        }.getOrDefault(0L)
    }

    private fun absoluteUrl(url: String): String = when {
        url.startsWith("http://") || url.startsWith("https://") -> url
        url.startsWith("//") -> "https:$url"
        else -> "$baseUrl${if (url.startsWith("/")) url else "/$url"}"
    }

    private fun serializeSubtitles(tracks: List<Track>): String {
        if (tracks.isEmpty()) return ""
        return JsonArray(
            tracks.map { track ->
                JsonObject(
                    mapOf(
                        "url" to JsonPrimitive(track.url),
                        "lang" to JsonPrimitive(track.lang),
                    ),
                )
            },
        ).toString()
    }

    private fun parseSubtitles(internalData: String): List<Track> {
        if (internalData.isBlank()) return emptyList()
        return runCatching {
            internalData.parseAs<JsonArray>().mapNotNull { el ->
                val obj = el.jsonObject
                val url = obj["url"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
                    ?: return@mapNotNull null
                val lang = obj["lang"]?.jsonPrimitive?.content?.ifBlank { "Arabic" } ?: "Arabic"
                Track(url = url, lang = lang)
            }
        }.getOrDefault(emptyList())
    }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val EMPTY_TRPC_INPUT = """{"json":{}}"""
        private val GDRIVE_FILE_REGEX = Regex("""/file/d/([a-zA-Z0-9_-]+)""")
    }
}
