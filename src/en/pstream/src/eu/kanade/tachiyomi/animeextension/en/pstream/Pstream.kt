package eu.kanade.tachiyomi.animeextension.en.pstream

import android.net.Uri
import android.util.Base64
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.lib.universalextractor.UniversalExtractor
import eu.kanade.tachiyomi.lib.vidsrcextractor.VidsrcExtractor
import eu.kanade.tachiyomi.network.GET
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.OkHttpClient
import uy.kohesive.injekt.injectLazy
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Source
abstract class Pstream :
    AniSource(),
    ConfigurableAnimeSource {

    // TMDB read key sourced directly from https://pee.st frontend config
    private val tmdbApiKey = "db55323b8d3e4154498498a75642b381"
    private val apiBaseUrl = "https://api.themoviedb.org/3"

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(4)

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")
        .add("Origin", baseUrl)
        .add("Accept", "application/json, text/plain, */*")

    private val streamInterceptor = PstreamStreamInterceptor()

    override val streamInterceptors: List<StreamInterceptor> = listOf(streamInterceptor)

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val vidsrcExtractor by lazy { VidsrcExtractor(client, headers) }
    private val universalExtractor by lazy { UniversalExtractor(client) }
    private val vidrockHeaders: Headers by lazy {
        super.headersBuilder()
            .set("Referer", "https://vidrock.net/")
            .set("Origin", "https://vidrock.net")
            .build()
    }
    private val subtitleClient: OkHttpClient by lazy {
        client.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val request = GET("$apiBaseUrl/trending/all/day?api_key=$tmdbApiKey&page=$page", headers)
        val dto = client.newCall(request).execute().use { it.parseAs<SearchResponseDto>(json) }
        val animes = (dto.results ?: emptyList()).mapNotNull { it.toSAnime() }
        val hasNext = (dto.page ?: page) < (dto.total_pages ?: page)
        return AnimesPage(animes, hasNext)
    }

    // ============================== Latest ================================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val request = GET(
            "$apiBaseUrl/discover/movie?api_key=$tmdbApiKey&page=$page&sort_by=primary_release_date.desc&vote_count.gte=10",
            headers,
        )
        val dto = client.newCall(request).execute().use { it.parseAs<SearchResponseDto>(json) }
        val animes = (dto.results ?: emptyList()).mapNotNull { it.toSAnime("movie") }
        val hasNext = (dto.page ?: page) < (dto.total_pages ?: page)
        return AnimesPage(animes, hasNext)
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        var forcedType: String? = null
        val request = if (query.isNotBlank()) {
            GET("$apiBaseUrl/search/multi?api_key=$tmdbApiKey&query=${Uri.encode(query)}&page=$page", headers)
        } else {
            var mediaType = "trending"
            var sortBy = "popularity.desc"
            val genreIds = mutableListOf<String>()

            for (filter in filters) {
                when (filter) {
                    is Filters.MediaTypeFilter -> mediaType = filter.selected

                    is Filters.SortFilter -> sortBy = filter.selected

                    is Filters.GenreFilter -> {
                        filter.state.forEach { check ->
                            if (check.state) genreIds.add(check.value)
                        }
                    }

                    else -> {}
                }
            }

            val movieSort = when (sortBy) {
                "release_date.desc" -> "primary_release_date.desc"
                "title.asc" -> "original_title.asc"
                else -> sortBy
            }
            val tvSort = when (sortBy) {
                "release_date.desc" -> "first_air_date.desc"
                "title.asc" -> "original_name.asc"
                else -> sortBy
            }

            val endpoint = when (mediaType) {
                "movie" -> {
                    forcedType = "movie"
                    val genreParam = if (genreIds.isNotEmpty()) "&with_genres=${genreIds.joinToString(",")}" else ""
                    "$apiBaseUrl/discover/movie?api_key=$tmdbApiKey&page=$page&sort_by=$movieSort$genreParam"
                }

                "tv" -> {
                    forcedType = "tv"
                    val genreParam = if (genreIds.isNotEmpty()) "&with_genres=${genreIds.joinToString(",")}" else ""
                    "$apiBaseUrl/discover/tv?api_key=$tmdbApiKey&page=$page&sort_by=$tvSort$genreParam"
                }

                "anime" -> {
                    forcedType = "tv"
                    val allGenres = (listOf("16") + genreIds).distinct().joinToString(",")
                    "$apiBaseUrl/discover/tv?api_key=$tmdbApiKey&page=$page&sort_by=$tvSort&with_genres=$allGenres&with_original_language=ja"
                }

                else -> "$apiBaseUrl/trending/all/day?api_key=$tmdbApiKey&page=$page"
            }
            GET(endpoint, headers)
        }

        val dto = client.newCall(request).execute().use { it.parseAs<SearchResponseDto>(json) }
        val animes = (dto.results ?: emptyList()).mapNotNull { it.toSAnime(forcedType) }
        val hasNext = (dto.page ?: page) < (dto.total_pages ?: page)
        return AnimesPage(animes, hasNext)
    }

    override fun getFilterList(): AnimeFilterList = Filters.getFilterList()

    // ===================== Anime Details & Episodes =======================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val isMovie = anime.url.contains("/movie/")
        val id = anime.url.substringAfterLast("/").substringBefore("?")

        if (isMovie) {
            val updatedAnime = if (fetchDetails) {
                try {
                    client.newCall(GET("$apiBaseUrl/movie/$id?api_key=$tmdbApiKey", headers))
                        .execute().use { it.parseAs<MovieDetailsDto>(json).toSAnime(anime.url) }
                } catch (_: Exception) {
                    anime
                }
            } else {
                anime
            }
            val updatedEpisodes = if (fetchEpisodes) {
                listOf(
                    SEpisode.create().apply {
                        name = "Full Movie"
                        episode_number = 1.0f
                        url = if (anime.url.startsWith("/")) anime.url else "/movie/$id"
                    },
                )
            } else {
                episodes
            }
            return SAnimeUpdate(updatedAnime, updatedEpisodes)
        }

        val tvDetails = try {
            client.newCall(GET("$apiBaseUrl/tv/$id?api_key=$tmdbApiKey", headers))
                .execute().use { it.parseAs<TvDetailsDto>(json) }
        } catch (_: Exception) {
            null
        }

        val updatedAnime = if (fetchDetails) {
            tvDetails?.toSAnime(anime.url) ?: anime
        } else {
            anime
        }

        val updatedEpisodes = if (fetchEpisodes) {
            parseTvEpisodes(id, tvDetails)
        } else {
            episodes
        }

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private suspend fun parseTvEpisodes(id: String, tvDetails: TvDetailsDto?): List<SEpisode> {
        val showId = id.toLongOrNull() ?: return listOf(
            SEpisode.create().apply {
                name = "Episode 1"
                episode_number = 1.0f
                url = "/tv/$id?season=1&episode=1"
            },
        )

        val seasons = tvDetails?.seasons ?: emptyList()
        val validSeasons = seasons.filter {
            (it.season_number ?: 0) > 0 && (it.episode_count ?: 0) > 0
        }.ifEmpty {
            seasons.filter { (it.episode_count ?: 0) > 0 }
        }

        val episodeList = coroutineScope {
            validSeasons.map { season ->
                async(Dispatchers.IO) {
                    val seasonNum = season.season_number ?: 1
                    val count = season.episode_count ?: 1
                    val loaded = try {
                        client.newCall(GET("$apiBaseUrl/tv/$id/season/$seasonNum?api_key=$tmdbApiKey", headers))
                            .execute().use { res ->
                                val seasonDetails = res.parseAs<SeasonDetailsDto>(json)
                                seasonDetails.episodes.orEmpty().map { it.toSEpisode(showId, seasonNum) }
                            }
                    } catch (_: Exception) {
                        emptyList()
                    }

                    loaded.ifEmpty {
                        (1..count).map { epNum ->
                            SEpisode.create().apply {
                                name = "S$seasonNum E$epNum - Episode $epNum"
                                episode_number = epNum.toFloat()
                                url = "/tv/$id?season=$seasonNum&episode=$epNum"
                                scanlator = "Season $seasonNum"
                            }
                        }
                    }
                }
            }.awaitAll().flatten()
        }

        return episodeList.ifEmpty {
            listOf(
                SEpisode.create().apply {
                    name = "Episode 1"
                    episode_number = 1.0f
                    url = "/tv/$id?season=1&episode=1"
                },
            )
        }.distinctBy { it.url }.reversed()
    }

    // ========================== Hoster Discovery ==========================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val isMovie = episode.url.contains("/movie/")
        val id = if (isMovie) {
            episode.url.substringAfterLast("/").substringBefore("?")
        } else {
            episode.url.substringAfter("/tv/").substringBefore("?")
        }

        val parsedUri = Uri.parse("https://dummy.com${episode.url}")
        val season = parsedUri.getQueryParameter("season") ?: "1"
        val ep = parsedUri.getQueryParameter("episode") ?: "1"
        val path = if (isMovie) "movie/$id" else "tv/$id/$season/$ep"

        val hosters = mutableListOf(
            Hoster(hosterName = "All Servers (Auto / Multi-Quality)", hosterUrl = "vidrock:ALL:$path"),
        )

        try {
            val serverMap = client.newCall(GET("https://vidrock.net/api/$path", vidrockHeaders))
                .execute().use { it.parseAs<Map<String, VidrockServerDto?>>(json) }

            serverMap.forEach { (serverName, dto) ->
                if (dto != null && !dto.url.isNullOrBlank()) {
                    val lang = dto.language.orEmpty()
                    val langSuffix = if (lang.isNotBlank() && !lang.equals("English", true)) " [$lang]" else ""
                    val typeTag = dto.type?.uppercase()?.takeIf { it.isNotBlank() }?.let { " - $it" }.orEmpty()
                    hosters.add(
                        Hoster(
                            hosterName = "Server ($serverName$langSuffix$typeTag)",
                            hosterUrl = "vidrock:$serverName:$path",
                        ),
                    )
                }
            }
        } catch (_: Exception) {}

        if (hosters.size == 1) {
            listOf("Astra", "Lyra", "Elara", "Vega", "Atlas", "Orion").forEach { name ->
                hosters.add(Hoster(hosterName = "Server ($name)", hosterUrl = "vidrock:$name:$path"))
            }
        }

        hosters.add(Hoster(hosterName = "Server (VidSrc)", hosterUrl = "vidsrc:$path"))
        hosters.add(Hoster(hosterName = "Server (Vidfast)", hosterUrl = "vidfast:$path"))
        hosters.add(Hoster(hosterName = "Server (MoviesAPI)", hosterUrl = "moviesapi:$path"))
        hosters.add(Hoster(hosterName = "Server (2Embed)", hosterUrl = "2embed:$path"))

        return orderHostersByPref(hosters)
    }

    private fun orderHostersByPref(hosters: List<Hoster>): List<Hoster> {
        val prefServer = preferences.getString(PREF_HOSTER_KEY, PREF_HOSTER_DEFAULT) ?: PREF_HOSTER_DEFAULT
        return hosters.sortedByDescending { it.hosterName.contains(prefServer, ignoreCase = true) }
    }

    // ========================= Stream Extraction ==========================
    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val rawUrl = hoster.hosterUrl
        val path = when {
            rawUrl.startsWith("vidrock:") -> rawUrl.removePrefix("vidrock:").substringAfter(":")
            else -> rawUrl.substringAfter(":")
        }
        val subTracks = fetchSubtitles(path)
        val videos = when {
            rawUrl.startsWith("vidrock:ALL:") -> extractAllVidrock(path, subTracks)

            rawUrl.startsWith("vidrock:") -> {
                val targetServer = rawUrl.removePrefix("vidrock:").substringBefore(":")
                extractSingleVidrock(targetServer, path, subTracks)
                    .ifEmpty { extractAllVidrock(path, subTracks) }
            }

            rawUrl.startsWith("vidsrc:") -> {
                try {
                    vidsrcExtractor.videosFromUrl(
                        "https://vidsrc.to/embed/$path",
                        hosterName = "VidSrc",
                        subtitleList = subTracks,
                    )
                } catch (_: Exception) {
                    emptyList()
                }
            }

            rawUrl.startsWith("vidfast:") -> extractUniversal("https://vidfast.vc/$path", "Vidfast", subTracks)

            rawUrl.startsWith("moviesapi:") -> extractUniversal("https://moviesapi.club/$path", "MoviesAPI", subTracks)

            rawUrl.startsWith("2embed:") -> extractUniversal("https://www.2embed.cc/embed/$path", "2Embed", subTracks)

            else -> emptyList()
        }

        val distinctSubs = subTracks.distinctBy { it.url }
        return videos
            .distinctBy { it.videoUrl }
            .map { v ->
                streamInterceptor.registerUrl(v.videoUrl)
                Video(
                    videoUrl = v.videoUrl,
                    videoTitle = v.videoTitle,
                    headers = v.headers,
                    audioTracks = v.audioTracks,
                    subtitleTracks = (v.subtitleTracks.orEmpty() + distinctSubs).distinctBy { it.url },
                )
            }
            .sortVideos()
    }

    private fun fetchSubtitles(subPath: String): List<Track> {
        return try {
            val subHeaders = super.headersBuilder()
                .set("Referer", "https://vidrock.net/")
                .build()
            subtitleClient.newCall(GET("https://sub.vdrk.site/v2/$subPath", subHeaders))
                .execute().use { res ->
                    res.parseAs<List<SubtitleDto>>(json).mapNotNull { sub ->
                        val subUrl = sub.file ?: sub.url ?: return@mapNotNull null
                        if (subUrl.isBlank()) return@mapNotNull null
                        val label = sub.display ?: sub.label ?: sub.language ?: "Subtitle"
                        Track(subUrl, label)
                    }
                }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private suspend fun extractAllVidrock(vPath: String, subTracks: List<Track>): List<Video> = coroutineScope {
        val serverMap: Map<String, VidrockServerDto?> = try {
            client.newCall(GET("https://vidrock.net/api/$vPath", vidrockHeaders))
                .execute().use { it.parseAs<Map<String, VidrockServerDto?>>(json) }
        } catch (_: Exception) {
            emptyMap()
        }

        serverMap.entries.mapNotNull { (serverName, serverDto) ->
            if (serverDto == null || serverDto.url.isNullOrBlank()) return@mapNotNull null
            async(Dispatchers.IO) {
                resolveVidrockServer(serverName, serverDto, subTracks)
            }
        }.awaitAll().flatten()
    }

    private fun extractSingleVidrock(serverName: String, vPath: String, subTracks: List<Track>): List<Video> {
        return try {
            val serverMap = client.newCall(GET("https://vidrock.net/api/$vPath", vidrockHeaders))
                .execute().use { it.parseAs<Map<String, VidrockServerDto?>>(json) }
            val dto = serverMap[serverName] ?: return emptyList()
            resolveVidrockServer(serverName, dto, subTracks)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun resolveVidrockServer(
        serverName: String,
        serverDto: VidrockServerDto,
        subTracks: List<Track>,
    ): List<Video> {
        val encrypted = serverDto.url ?: return emptyList()
        val streamUrl = decryptVidrock(encrypted)
        if (streamUrl.isBlank()) return emptyList()
        streamInterceptor.registerUrl(streamUrl)

        val lang = serverDto.language.orEmpty()
        val langSuffix = if (lang.isNotBlank() && !lang.equals("English", true)) " [$lang]" else ""
        val prefix = "$serverName$langSuffix - "

        return try {
            if (streamUrl.contains(".m3u8", ignoreCase = true) || serverDto.type.equals("hls", ignoreCase = true)) {
                playlistUtils.extractFromHls(
                    playlistUrl = streamUrl,
                    referer = "https://vidrock.net/",
                    masterHeaders = vidrockHeaders,
                    videoHeaders = vidrockHeaders,
                    videoNameGen = { q -> "$prefix$q" },
                    subtitleList = subTracks,
                )
            } else if (serverName.equals("Astra", ignoreCase = true)) {
                val astraItems = client.newCall(GET(streamUrl, vidrockHeaders))
                    .execute().use { it.parseAs<List<AstraItemDto>>(json) }
                astraItems.mapNotNull { item ->
                    val url = item.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    val res = item.resolution ?: 720
                    Video(
                        videoUrl = url,
                        videoTitle = "$prefix${res}p (MP4)",
                        headers = vidrockHeaders,
                        subtitleTracks = subTracks,
                    )
                }
            } else {
                listOf(
                    Video(
                        videoUrl = streamUrl,
                        videoTitle = "${prefix}Direct Stream",
                        headers = vidrockHeaders,
                        subtitleTracks = subTracks,
                    ),
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun extractUniversal(embedUrl: String, hosterLabel: String, subTracks: List<Track>): List<Video> {
        val embedHeaders = super.headersBuilder()
            .set("Referer", embedUrl)
            .build()
        return try {
            universalExtractor.videosFromUrl(embedUrl, embedHeaders, prefix = "$hosterLabel - ").map { v ->
                Video(
                    videoUrl = v.videoUrl,
                    videoTitle = v.videoTitle,
                    headers = embedHeaders,
                    audioTracks = v.audioTracks,
                    subtitleTracks = (v.subtitleTracks.orEmpty() + subTracks).distinctBy { it.url },
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun decryptVidrock(b64url: String): String {
        return runCatching {
            val decoded = Base64.decode(b64url, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            if (decoded.size < 28) return@runCatching ""
            val iv = decoded.copyOfRange(0, 12)
            val ciphertextAndTag = decoded.copyOfRange(12, decoded.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(VIDROCK_AES_KEY, "AES"), GCMParameterSpec(128, iv))
            String(cipher.doFinal(ciphertextAndTag), Charsets.UTF_8)
        }.getOrDefault("")
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        return sortedByDescending {
            when {
                it.videoTitle.contains(quality) -> 3
                it.videoTitle.contains("1080") -> 2
                it.videoTitle.contains("720") -> 1
                else -> 0
            }
        }
    }

    // ============================== Settings ==============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_HOSTER_KEY,
            title = "Preferred Server",
            summary = "%s",
            entries = listOf(
                "All Servers (Auto / Multi-Quality)",
                "Astra",
                "Lyra",
                "Elara",
                "Vega",
                "VidSrc",
                "Vidfast",
                "MoviesAPI",
                "2Embed",
            ),
            entryValues = listOf(
                "All Servers",
                "Astra",
                "Lyra",
                "Elara",
                "Vega",
                "VidSrc",
                "Vidfast",
                "MoviesAPI",
                "2Embed",
            ),
            default = PREF_HOSTER_DEFAULT,
        )

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred Quality",
            summary = "%s",
            entries = listOf("1080p", "720p", "480p", "360p"),
            entryValues = listOf("1080", "720", "480", "360"),
            default = PREF_QUALITY_DEFAULT,
        )
    }

    companion object {
        private const val PREF_HOSTER_KEY = "preferred_hoster"
        private const val PREF_HOSTER_DEFAULT = "All Servers"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"

        private val VIDROCK_AES_KEY = "7f3e9c2a8b5d1f4e6a9c3b7d2e5f8a1c4b6d9e2f5a8c1b4d7e9f2a5c8b1d4e7f"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
