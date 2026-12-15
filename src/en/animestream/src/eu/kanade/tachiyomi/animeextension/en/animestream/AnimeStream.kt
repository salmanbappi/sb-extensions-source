package eu.kanade.tachiyomi.animeextension.en.animestream

import android.net.Uri
import android.util.Base64
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Response
import uy.kohesive.injekt.injectLazy
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

@Source
abstract class AnimeStream :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    override fun headersBuilder() = super.headersBuilder()
        .add("Referer", "$baseUrl/")

    // ============================== Popular ==============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(GET("$baseUrl/api/v1/videos/popular?limit=20&page=$page", headers)).execute().use(::parsePopularAnime)
    }

    private fun parsePopularAnime(response: Response): AnimesPage {
        val popularList = response.parseAs<List<PopularItemDto>>(json)
        val animeList = popularList.map { item ->
            SAnime.create().apply {
                title = item.title.orEmpty()
                url = if (item.type == "movie") "/content/${item.content_id.orEmpty()}" else "/series/${item.content_id.orEmpty()}"
                thumbnail_url = item.image?.replace("/60x90/", "/480x720/")
            }
        }
        return AnimesPage(animeList, animeList.size >= 20)
    }

    // ============================== Latest ==============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(GET("$baseUrl/api/v1/videos/new?limit=20&page=$page", headers)).execute().use(::parsePopularAnime)
    }

    // ============================== Search ==============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        val type = filters.filterIsInstance<TypeFilter>().firstOrNull()?.getSelectedValue().orEmpty()
        val genre = filters.filterIsInstance<GenreFilter>().firstOrNull()?.getSelectedValue().orEmpty()
        val year = filters.filterIsInstance<YearFilter>().firstOrNull()?.getSelectedValue().orEmpty()
        val status = filters.filterIsInstance<StatusFilter>().firstOrNull()?.getSelectedValue().orEmpty()
        val audio = filters.filterIsInstance<AudioFilter>().firstOrNull()?.getSelectedValue().orEmpty()

        val isBlankQuery = query.isBlank()
        val hasFilters = type.isNotBlank() || genre.isNotBlank() || year.isNotBlank() || status.isNotBlank() || audio.isNotBlank()

        if (isBlankQuery && !hasFilters) {
            return@withContext getPopularAnime(page)
        }

        val urlBuilder = "$baseUrl/api/v1/search".toHttpUrl().newBuilder().apply {
            if (!isBlankQuery) {
                addQueryParameter("query", query)
            }
            addQueryParameter("page", page.toString())
            addQueryParameter("limit", "24")

            if (type.isNotBlank()) addQueryParameter("t", type)
            if (genre.isNotBlank()) addQueryParameter("genre", genre)
            if (year.isNotBlank()) addQueryParameter("year", year)
            if (status.isNotBlank()) addQueryParameter("status", status)
            if (audio.isNotBlank()) addQueryParameter("audio", audio)
        }
        val responseData = client.newCall(GET(urlBuilder.build(), headers)).execute().use { it.body.string().trim() }
        if (responseData.startsWith("[")) {
            val popularList = responseData.parseAs<List<PopularItemDto>>(json)
            val animeList = popularList.map { item ->
                SAnime.create().apply {
                    title = item.title.orEmpty()
                    url = if (item.type == "movie") "/content/${item.content_id.orEmpty()}" else "/series/${item.content_id.orEmpty()}"
                    thumbnail_url = item.image?.replace("/60x90/", "/480x720/")
                }
            }
            return@withContext AnimesPage(animeList, animeList.size >= 20)
        }

        val searchResult = responseData.parseAs<SearchResponseDto>(json)
        val animeList = mutableListOf<SAnime>()

        searchResult.series?.forEach { item ->
            animeList.add(
                SAnime.create().apply {
                    title = item.title.orEmpty()
                    url = "/series/${item.content_id.orEmpty()}"
                    thumbnail_url = item.image?.replace("/60x90/", "/480x720/")
                },
            )
        }

        searchResult.movies?.forEach { item ->
            animeList.add(
                SAnime.create().apply {
                    title = item.title.orEmpty()
                    url = "/content/${item.content_id.orEmpty()}"
                    thumbnail_url = item.image?.replace("/60x90/", "/480x720/")
                },
            )
        }

        AnimesPage(animeList, animeList.size >= 24)
    }

    // ============================== Details & Episodes ==============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = withContext(Dispatchers.IO) {
        coroutineScope {
            val isMovie = anime.url.startsWith("/content/")

            val detailsDeferred = if (fetchDetails) {
                async {
                    client.newCall(GET("$baseUrl/api/v1${anime.url}", headers)).awaitSuccess().use {
                        it.parseAs<DetailsResponseDto>(json)
                    }
                }
            } else {
                null
            }

            val episodesDeferred = if (fetchEpisodes) {
                async<List<SEpisode>> {
                    val showThumbnails = preferences.getBoolean(PREF_SHOW_THUMBNAILS_KEY, true)
                    if (isMovie) {
                        listOf(
                            SEpisode.create().apply {
                                url = anime.url
                                name = "Movie"
                                episode_number = 1.0f
                                date_upload = 0L
                            },
                        )
                    } else {
                        val seriesId = anime.url.substringAfterLast("/")
                        val details = client.newCall(GET("$baseUrl/api/v1/series/$seriesId", headers))
                            .awaitSuccess().use { it.parseAs<DetailsResponseDto>(json) }
                        val seasons = details.seasons ?: return@async emptyList()
                        val totalSeasons = seasons.size

                        val pageTasks = mutableListOf<SeasonPageTask>()
                        seasons.forEachIndexed { seasonIdx, season ->
                            val count = season.episode_count ?: 20
                            val totalPages = if (count > 0) ((count - 1) / 20) + 1 else 1
                            for (page in 1..totalPages) {
                                pageTasks.add(SeasonPageTask(seasonIdx, season, page))
                            }
                        }

                        val epEntries = pageTasks.parallelCatchingFlatMap { task ->
                            val season = task.season
                            val seasonContentId = season.content_id ?: return@parallelCatchingFlatMap emptyList<EpisodeEntry>()
                            val page = task.page
                            val seasonEpisodes = client.newCall(
                                GET("$baseUrl/api/v1/season/$seasonContentId/episodes?limit=20&page=$page", headers),
                            ).awaitSuccess().use { it.parseAs<List<EpisodeItemDto>>(json) }

                            seasonEpisodes.map { ep ->
                                val epNum = ep.episode_number ?: 1.0f
                                val epNumStr = if (epNum % 1f == 0f) epNum.toInt().toString() else epNum.toString()
                                val epTitle = ep.title?.trim()
                                val seasonTitle = season.title.orEmpty()
                                val isSeasonMovie = seasonTitle.contains("Movie", ignoreCase = true)
                                val seasonNum = if (!isSeasonMovie) {
                                    SEASON_REGEX.find(seasonTitle)?.groupValues?.get(1)?.toIntOrNull()
                                        ?: (season.season_number ?: (task.seasonIdx + 1))
                                } else {
                                    season.season_number ?: (task.seasonIdx + 1)
                                }

                                val nameFormatted = when {
                                    isSeasonMovie -> {
                                        if (!epTitle.isNullOrBlank()) {
                                            "Movie - $epTitle"
                                        } else {
                                            "Movie"
                                        }
                                    }

                                    !epTitle.isNullOrBlank() && !epTitle.equals("Episode $epNumStr", ignoreCase = true) -> {
                                        if (totalSeasons > 1) "S$seasonNum Ep. $epNumStr - $epTitle" else "Ep. $epNumStr - $epTitle"
                                    }

                                    else -> {
                                        if (totalSeasons > 1) "Season $seasonNum Episode $epNumStr" else "Episode $epNumStr"
                                    }
                                }

                                EpisodeEntry(
                                    seasonIdx = task.seasonIdx,
                                    episodeNumber = epNum,
                                    episode = SEpisode.create().apply {
                                        url = "/episode/${ep.content_id.orEmpty()}"
                                        name = nameFormatted
                                        episode_number = epNum
                                        date_upload = 0L
                                        summary = ep.description
                                        preview_url = if (showThumbnails) ep.image else null
                                        scanlator = getScanlatorLabel(ep.audio_locales)
                                    },
                                )
                            }
                        }

                        epEntries
                            .sortedWith(compareByDescending<EpisodeEntry> { it.seasonIdx }.thenByDescending { it.episodeNumber })
                            .map { it.episode }
                    }
                }
            } else {
                null
            }

            val updatedAnime = detailsDeferred?.await()?.let { details ->
                val scoreVal = details.rating_avg?.let { it * 2 } ?: details.score?.let { it / 10.0 }
                val scorePosition = preferences.getString(PREF_SCORE_POSITION_KEY, "top") ?: "top"
                SAnime.create().apply {
                    url = anime.url
                    title = details.title.orEmpty()
                    genre = details.genre?.mapNotNull { it.title }?.joinToString(", ")
                    description = buildDescription(details.description, scoreVal, scorePosition)
                    thumbnail_url = details.images?.find { it.type == "poster_tall" }?.url ?: details.image
                    status = SAnime.UNKNOWN
                }
            }

            SAnimeUpdate(updatedAnime ?: anime, episodesDeferred?.await() ?: episodes)
        }
    }

    private fun formatScore(score: Double?): String? {
        if (score == null || score <= 0.0) return null
        val stars = buildString {
            val full = (score / 2).toInt().coerceIn(0, 5)
            repeat(full) { append("★") }
            repeat(5 - full) { append("☆") }
        }
        return "$stars ${"%.2f".format(score)}"
    }

    private fun buildDescription(raw: String?, score: Double?, position: String): String {
        val scoreStr = formatScore(score) ?: return raw.orEmpty()
        return when (position) {
            "top" -> "$scoreStr\n\n${raw.orEmpty()}"
            "bottom" -> "${raw.orEmpty()}\n\n$scoreStr"
            else -> raw.orEmpty()
        }
    }

    private fun getScanlatorLabel(locales: List<String>?): String? {
        if (locales.isNullOrEmpty()) return null
        val hasSub = locales.contains("ja-JP")
        val hasDub = locales.any { it != "ja-JP" }
        return when {
            hasSub && hasDub -> "Sub, Dub"
            hasDub -> "Dub"
            hasSub -> "Sub"
            else -> null
        }
    }

    // ============================== Hosters (Lazy Stream Resolution) ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val isMovie = episode.url.startsWith("/content/")
        val contentId = episode.url.substringAfterLast("/")
        val typePath = if (isMovie) "movie" else "episode"

        val mediaData = client.newCall(GET("$baseUrl/api/v1/$typePath/$contentId/media/hls/ja-JP", headers))
            .awaitSuccess().use { it.parseAs<MediaResponseDto>(json) }
        val mediaId = mediaData.media_id.orEmpty()

        val hosters = mutableListOf<Hoster>()

        // 1. Process Main HLS Stream
        mediaData.hls?.let { hls ->
            val locale = hls.locale ?: "ja-JP"
            val playlist = hls.playlist ?: ""
            val data = HosterData(locale, playlist, mediaId, hls.hard_subs ?: emptyList())
            hosters.add(
                Hoster(
                    hosterName = getLocaleName(locale),
                    hosterUrl = json.encodeToString(data),
                ),
            )
        }

        // 2. Process alternative dubbed streams
        mediaData.versions?.hls?.forEach { version ->
            val locale = version.locale ?: ""
            val playlist = version.playlist ?: ""
            val data = HosterData(locale, playlist, mediaId, version.hard_subs ?: emptyList())
            hosters.add(
                Hoster(
                    hosterName = getLocaleName(locale),
                    hosterUrl = json.encodeToString(data),
                ),
            )
        }

        return hosters.distinctBy { it.hosterName }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val hosterData = hoster.hosterUrl.parseAs<HosterData>(json)
        val videoList = mutableListOf<Video>()

        if (proxy == null) {
            proxy = LocalProxyServer(client, headers)
        }
        proxy!!.start("$baseUrl/")

        val mediaId = hosterData.mediaId.ifBlank { extractMediaId(hosterData.playlist) }

        // Extract videos from main playlist
        if (hosterData.playlist.isNotBlank()) {
            val langName = getLocaleName(hosterData.locale)
            val proxiedPlaylistUrl = getProxyUrl(hosterData.playlist, mediaId)

            val extracted = playlistUtils.extractFromHls(
                playlistUrl = proxiedPlaylistUrl,
                masterHeaders = headers,
                videoHeaders = headers,
                videoNameGen = { quality -> "$langName - $quality" },
            )
            videoList.addAll(extracted)
        }

        // Extract videos from hardsubs playlists
        hosterData.hardSubs.forEach { sub ->
            sub.playlist?.let { playlistUrl ->
                val langName = getLocaleName(hosterData.locale)
                val subLang = getLocaleName(sub.locale ?: "en-US")
                val proxiedPlaylistUrl = getProxyUrl(playlistUrl, mediaId)

                val extracted = playlistUtils.extractFromHls(
                    playlistUrl = proxiedPlaylistUrl,
                    masterHeaders = headers,
                    videoHeaders = headers,
                    videoNameGen = { quality -> "$langName [Hardsub: $subLang] - $quality" },
                )
                videoList.addAll(extracted)
            }
        }

        return videoList
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, "720p") ?: "720p"
        val audioType = preferences.getString(PREF_TYPE_KEY, "sub") ?: "sub"
        return this.sortedWith(
            compareByDescending<Video> { video ->
                val title = video.videoTitle
                if (audioType == "sub") {
                    title.contains("Japanese") || title.contains("Hardsub")
                } else {
                    title.contains("English") && !title.contains("Hardsub")
                }
            }
                .thenByDescending { it.videoTitle.contains(quality) }
                .thenByDescending { it.resolution ?: 0 },
        )
    }

    // ============================== Filter list ==============================

    override fun getFilterList() = AnimeFilterList(
        TypeFilter(),
        GenreFilter(),
        YearFilter(),
        StatusFilter(),
        AudioFilter(),
    )

    private fun extractMediaId(url: String): String = MEDIA_ID_REGEX.find(url)?.groupValues?.get(1) ?: ""

    private fun getLocaleName(locale: String): String = when (locale.lowercase()) {
        "ja-jp" -> "Japanese (RAW)"
        "en-us" -> "English"
        "de-de" -> "German"
        "fr-fr" -> "French"
        "it-it" -> "Italian"
        "es-es" -> "Spanish (Spain)"
        "es-419" -> "Spanish (LATAM)"
        "pt-br" -> "Portuguese (Brazil)"
        "ru-ru" -> "Russian"
        "ar-sa" -> "Arabic"
        "hi-in" -> "Hindi"
        "te-in" -> "Telugu"
        "ta-in" -> "Tamil"
        "th-th" -> "Thai"
        "vi-vn" -> "Vietnamese"
        "id-id" -> "Indonesian"
        "ms-my" -> "Malay"
        "zh-cn" -> "Chinese (Simplified)"
        "zh-hk" -> "Chinese (Traditional)"
        else -> locale.uppercase()
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = "1080p",
            title = "Preferred Quality",
            summary = "%s",
            entries = listOf("1080p", "720p", "480p"),
            entryValues = listOf("1080p", "720p", "480p"),
        )
        screen.addListPreference(
            key = PREF_TYPE_KEY,
            default = "sub",
            title = "Preferred Audio Type",
            summary = "%s",
            entries = listOf("Subbed", "Dubbed"),
            entryValues = listOf("sub", "dub"),
        )
        screen.addListPreference(
            key = PREF_SCORE_POSITION_KEY,
            default = "top",
            title = "Score Display Position",
            summary = "%s",
            entries = listOf("Top of description", "Bottom of description", "Disabled"),
            entryValues = listOf("top", "bottom", "disabled"),
        )
        screen.addSwitchPreference(
            key = PREF_SHOW_THUMBNAILS_KEY,
            default = true,
            title = "Show episode thumbnails",
            summary = "Fetch and display thumbnail images in the episode list.",
        )
    }

    // ============================== Filters ==============================

    private class TypeFilter :
        AnimeFilter.Select<String>(
            "Type",
            TYPES.map { it.first }.toTypedArray(),
        ) {
        fun getSelectedValue() = TYPES[state].second
    }

    private class GenreFilter :
        AnimeFilter.Select<String>(
            "Genre",
            GENRES.map { it.first }.toTypedArray(),
        ) {
        fun getSelectedValue() = GENRES[state].second
    }

    private class YearFilter :
        AnimeFilter.Select<String>(
            "Year",
            YEARS.map { it.first }.toTypedArray(),
        ) {
        fun getSelectedValue() = YEARS[state].second
    }

    private class StatusFilter :
        AnimeFilter.Select<String>(
            "Status",
            STATUS.map { it.first }.toTypedArray(),
        ) {
        fun getSelectedValue() = STATUS[state].second
    }

    private class AudioFilter :
        AnimeFilter.Select<String>(
            "Audio",
            AUDIO.map { it.first }.toTypedArray(),
        ) {
        fun getSelectedValue() = AUDIO[state].second
    }

    // ============================== DTOs & Helper Classes ==============================

    private data class SeasonPageTask(
        val seasonIdx: Int,
        val season: SeasonDto,
        val page: Int,
    )

    private data class EpisodeEntry(
        val seasonIdx: Int,
        val episodeNumber: Float,
        val episode: SEpisode,
    )

    @Serializable
    private data class HosterData(
        val locale: String = "ja-JP",
        val playlist: String = "",
        val mediaId: String = "",
        val hardSubs: List<SubtitleDto> = emptyList(),
    )

    @Serializable
    private data class PopularItemDto(
        val content_id: String? = null,
        val title: String? = null,
        val image: String? = null,
        val type: String? = null,
    )

    @Serializable
    private data class SearchResponseDto(
        val series: List<PopularItemDto>? = null,
        val movies: List<PopularItemDto>? = null,
    )

    @Serializable
    private data class ImageDto(
        val url: String? = null,
        val type: String? = null,
    )

    @Serializable
    private data class GenreDto(
        val title: String? = null,
        val name: String? = null,
    )

    @Serializable
    private data class SeasonDto(
        val content_id: String? = null,
        val title: String? = null,
        val season_number: Int? = null,
        val episode_count: Int? = null,
    )

    @Serializable
    private data class DetailsResponseDto(
        val content_id: String? = null,
        val title: String? = null,
        val description: String? = null,
        val images: List<ImageDto>? = null,
        val image: String? = null,
        val score: Double? = null,
        val rating_avg: Double? = null,
        val seasons: List<SeasonDto>? = null,
        val genre: List<GenreDto>? = null,
    )

    @Serializable
    private data class EpisodeItemDto(
        val content_id: String? = null,
        val title: String? = null,
        val episode_number: Float? = null,
        val image: String? = null,
        val description: String? = null,
        val audio_locales: List<String>? = null,
    )

    @Serializable
    private data class SubtitleDto(
        val locale: String? = null,
        val playlist: String? = null,
    )

    @Serializable
    private data class HlsDto(
        val locale: String? = null,
        val playlist: String? = null,
        val hard_subs: List<SubtitleDto>? = null,
    )

    @Serializable
    private data class VersionsDto(
        val hls: List<HlsDto>? = null,
    )

    @Serializable
    private data class MediaResponseDto(
        val media_id: String? = null,
        val hls: HlsDto? = null,
        val versions: VersionsDto? = null,
    )

    private fun getProxyUrl(targetUrl: String, mediaId: String): String {
        val port = proxy?.port ?: 0
        if (port <= 0) return targetUrl
        val encodedUrl = Base64.encodeToString(targetUrl.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val ext = if (targetUrl.contains(".m3u8") || targetUrl.contains("mpegurl")) "playlist.m3u8" else "key.bin"
        return "http://127.0.0.1:$port/proxy/$ext?url=$encodedUrl&media_id=$mediaId"
    }

    companion object {
        private val SEASON_REGEX = Regex("""(?i)Season\s+(\d+)""")
        private val MEDIA_ID_REGEX = Regex("""/([a-f0-9]{32})_[^/]+/""")

        private var proxy: LocalProxyServer? = null

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_TYPE_KEY = "pref_type"
        private const val PREF_SCORE_POSITION_KEY = "pref_score_position"
        private const val PREF_SHOW_THUMBNAILS_KEY = "pref_show_thumbnails"

        private val GENRES = listOf(
            Pair("Any", ""),
            Pair("Action", "action"),
            Pair("Adventure", "adventure"),
            Pair("Comedy", "comedy"),
            Pair("Drama", "drama"),
            Pair("Fantasy", "fantasy"),
            Pair("Horror", "horror"),
            Pair("Music", "music"),
            Pair("Mystery", "mystery"),
            Pair("Post-Apocalyptic", "post-apocalyptic"),
            Pair("Romance", "romance"),
            Pair("Sci-Fi", "sci-fi"),
            Pair("Seinen", "seinen"),
            Pair("Shojo", "shojo"),
            Pair("Shonen", "shonen"),
            Pair("Slice of Life", "slice-of-life"),
            Pair("Sports", "sports"),
            Pair("Supernatural", "supernatural"),
            Pair("Thriller", "thriller"),
        )

        private val TYPES = listOf(
            Pair("Any", ""),
            Pair("Series", "series"),
            Pair("Movies", "movies"),
        )

        private val YEARS = listOf(Pair("Any", "")) + (2026 downTo 1970).map { Pair(it.toString(), it.toString()) }

        private val STATUS = listOf(
            Pair("Any", ""),
            Pair("Ongoing", "ongoing"),
            Pair("Completed", "completed"),
        )

        private val AUDIO = listOf(
            Pair("Any", ""),
            Pair("Subbed", "sub"),
            Pair("Dubbed", "dub"),
        )
    }
}

private class LocalProxyServer(
    private val client: okhttp3.OkHttpClient,
    private val baseHeaders: Headers,
) {
    private val executor = Executors.newCachedThreadPool()
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    val port: Int
        get() = serverSocket?.let {
            if (it.isClosed) 0 else it.localPort
        } ?: 0

    @Volatile
    private var refererUrl: String = "https://anime.uniquestream.net/"

    fun start(referer: String = refererUrl) {
        refererUrl = referer
        if (running.get() && serverSocket?.isClosed == false) return
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        try {
            serverSocket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
            running.set(true)
            executor.execute {
                while (running.get() && serverSocket?.isClosed == false) {
                    try {
                        val socket = serverSocket?.accept() ?: break
                        executor.execute { handleClient(socket) }
                    } catch (e: Exception) {
                        if (serverSocket?.isClosed == true || !running.get()) {
                            break
                        }
                    }
                }
            }
        } catch (e: Exception) {
            running.set(false)
        }
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
    }

    private fun handleClient(socket: Socket) {
        socket.use { s ->
            val input = s.getInputStream()
            val output = s.getOutputStream()
            val firstLine = input.bufferedReader().readLine() ?: return
            val parts = firstLine.split(" ")
            if (parts.size >= 2 && parts[0] == "GET") {
                val path = parts[1]
                routeRequest(path, output)
            }
        }
    }

    private fun routeRequest(path: String, output: OutputStream) {
        val uri = Uri.parse("http://127.0.0.1$path")
        val encodedUrl = uri.getQueryParameter("url") ?: return
        val mediaId = uri.getQueryParameter("media_id") ?: ""
        val targetUrl = String(Base64.decode(encodedUrl, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))

        try {
            if (path.contains("playlist.m3u8")) {
                servePlaylist(targetUrl, mediaId, output)
            } else if (path.contains("key.bin")) {
                serveKey(targetUrl, mediaId, output)
            }
        } catch (e: Exception) {
            try {
                output.write("HTTP/1.1 500 Internal Server Error\r\nConnection: close\r\n\r\n".toByteArray())
            } catch (_: Exception) {}
        }
    }

    private fun servePlaylist(targetUrl: String, mediaId: String, output: OutputStream) {
        val reqHeaders = baseHeaders.newBuilder()
            .set("Referer", refererUrl)
            .build()

        val response = client.newCall(GET(targetUrl, reqHeaders)).execute()
        if (!response.isSuccessful) {
            output.write("HTTP/1.1 ${response.code} Error\r\nConnection: close\r\n\r\n".toByteArray())
            response.close()
            return
        }

        val content = response.body.string()
        response.close()
        val lines = content.split(Regex("""\r?\n"""))
        val builder = StringBuilder(content.length * 2)

        for (line in lines) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) {
                builder.append("\n")
                continue
            }

            if (trimmed.startsWith("#")) {
                val uriRegex = Regex("""URI=["']?([^"',\s>]+)["']?""")
                uriRegex.find(trimmed)?.let { match ->
                    val uriValue = match.groupValues[1]
                    val resolvedUri = targetUrl.toHttpUrl().resolve(uriValue)?.toString() ?: uriValue
                    val proxiedUri = if (resolvedUri.contains(".m3u8") || resolvedUri.contains("key") || resolvedUri.contains("playlist")) {
                        getProxyUrl(resolvedUri, mediaId)
                    } else {
                        resolvedUri
                    }
                    builder.append(trimmed.replace(uriValue, proxiedUri))
                } ?: builder.append(trimmed)
            } else {
                val resolvedUri = targetUrl.toHttpUrl().resolve(trimmed)?.toString() ?: trimmed
                if (resolvedUri.contains(".m3u8")) {
                    builder.append(getProxyUrl(resolvedUri, mediaId))
                } else {
                    builder.append(resolvedUri)
                }
            }
            builder.append("\n")
        }

        val bodyBytes = builder.toString().toByteArray()
        output.write("HTTP/1.1 200 OK\r\n".toByteArray())
        output.write("Content-Length: ${bodyBytes.size}\r\n".toByteArray())
        output.write("Content-Type: application/vnd.apple.mpegurl\r\n".toByteArray())
        output.write("Connection: close\r\n\r\n".toByteArray())
        output.write(bodyBytes)
        output.flush()
    }

    private fun serveKey(targetUrl: String, mediaId: String, output: OutputStream) {
        val reqHeaders = baseHeaders.newBuilder()
            .set("Referer", refererUrl)
            .add("x-am-media-id", mediaId)
            .build()

        val keyText = client.newCall(GET(targetUrl, reqHeaders)).execute().use { response ->
            if (!response.isSuccessful) {
                output.write("HTTP/1.1 ${response.code} Error\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
            response.body.string().trim()
        }
        val decryptedKey = decryptKey(keyText, mediaId)

        output.write("HTTP/1.1 200 OK\r\n".toByteArray())
        output.write("Content-Length: ${decryptedKey.size}\r\n".toByteArray())
        output.write("Content-Type: application/octet-stream\r\n".toByteArray())
        output.write("Connection: close\r\n\r\n".toByteArray())
        output.write(decryptedKey)
        output.flush()
    }

    private fun getProxyUrl(targetUrl: String, mediaId: String): String {
        val encodedUrl = Base64.encodeToString(targetUrl.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val ext = if (targetUrl.contains(".m3u8") || targetUrl.contains("mpegurl")) "playlist.m3u8" else "key.bin"
        return "http://127.0.0.1:$port/proxy/$ext?url=$encodedUrl&media_id=$mediaId"
    }

    private fun decryptKey(encryptedBase64: String, mediaId: String): ByteArray {
        val encryptedBytes = Base64.decode(encryptedBase64, Base64.DEFAULT)
        val md = MessageDigest.getInstance("SHA-256")
        val keySalt = md.digest(("key" + mediaId).toByteArray(Charsets.UTF_8)).copyOfRange(0, 16)
        md.reset()
        val ivSalt = md.digest(("iv" + mediaId).toByteArray(Charsets.UTF_8)).copyOfRange(0, 16)
        val secretKey = SecretKeySpec(keySalt, "AES")
        val ivSpec = IvParameterSpec(ivSalt)
        val cipher = Cipher.getInstance("AES/CBC/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, secretKey, ivSpec)
        val decryptedFull = cipher.doFinal(encryptedBytes)
        return decryptedFull.copyOfRange(0, 16)
    }
}
