package eu.kanade.tachiyomi.animeextension.en.oneshows

import android.app.Application
import android.content.SharedPreferences
import android.net.Uri
import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import aniyomi.lib.m3u8server.M3u8Integration
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.lib.universalextractor.UniversalExtractor
import eu.kanade.tachiyomi.network.GET
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Response
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import uy.kohesive.injekt.injectLazy
import java.text.SimpleDateFormat
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Oneshows :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val json: Json by injectLazy()
    private val preferences by getPreferencesLazy {
        val currentHoster = getString(PREF_HOSTER_KEY, null)
        if (currentHoster == null || currentHoster == "Vidzee") {
            edit().putString(PREF_HOSTER_KEY, PREF_HOSTER_DEFAULT).apply()
        }
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(2)

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "$baseUrl/")
        .add("Accept", "application/json, text/plain, */*")

    private val universalExtractor by lazy { UniversalExtractor(network.client) }
    private val playlistUtils by lazy { PlaylistUtils(network.client, headers) }
    private val m3u8Integration by lazy { M3u8Integration(network.client) }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val request = GET("$baseUrl/api/trending/tv/day?page=$page", headers)
        val response = client.newCall(request).execute()
        val dto = response.parseAs<SearchResponseDto>(json)
        val animes = (dto.results ?: emptyList()).mapNotNull { it.toSAnime() }
        val hasNext = (dto.page ?: page) < (dto.total_pages ?: page)
        return AnimesPage(animes, hasNext)
    }

    // ============================== Latest ================================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val request = GET("$baseUrl/api/discover/tv?page=$page&sort_by=first_air_date.desc", headers)
        val response = client.newCall(request).execute()
        val dto = response.parseAs<SearchResponseDto>(json)
        val animes = (dto.results ?: emptyList()).mapNotNull { it.toSAnime() }
        val hasNext = (dto.page ?: page) < (dto.total_pages ?: page)
        return AnimesPage(animes, hasNext)
    }

    // =============================== Search ===============================
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val request = if (query.isNotBlank()) {
            GET("$baseUrl/api/search/query?query=${Uri.encode(query)}&page=$page", headers)
        } else {
            var mediaType = "tv"
            var sortBy = "popularity.desc"
            val genreIds = mutableListOf<String>()

            for (filter in filters) {
                when (filter) {
                    is Filters.TypeFilter -> {
                        when (filter.toUriPart()) {
                            "movie" -> mediaType = "movie"

                            "anime_tv" -> {
                                mediaType = "tv"
                                genreIds.add("16")
                            }

                            "anime_movie" -> {
                                mediaType = "movie"
                                genreIds.add("16")
                            }

                            else -> mediaType = "tv"
                        }
                    }

                    is Filters.SortFilter -> {
                        val sortVal = filter.toUriPart()
                        sortBy = if (sortVal == "date.desc") {
                            if (mediaType == "movie") "primary_release_date.desc" else "first_air_date.desc"
                        } else {
                            sortVal
                        }
                    }

                    is Filters.GenreFilter -> {
                        genreIds.addAll(filter.getIncluded())
                    }

                    else -> {}
                }
            }

            val genreParam = if (genreIds.isNotEmpty()) "&with_genres=${genreIds.distinct().joinToString(",")}" else ""
            GET("$baseUrl/api/discover/$mediaType?page=$page&sort_by=$sortBy$genreParam", headers)
        }

        val response = client.newCall(request).execute()
        val dto = response.parseAs<SearchResponseDto>(json)
        val animes = (dto.results ?: emptyList()).mapNotNull { it.toSAnime() }
        val hasNext = (dto.page ?: page) < (dto.total_pages ?: page)
        return AnimesPage(animes, hasNext)
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        Filters.TypeFilter(),
        Filters.SortFilter(),
        Filters.GenreFilter(),
    )

    // ===================== Anime Details & Episodes =======================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val isMovie = anime.url.contains("movie")
        val id = anime.url.substringAfterLast("/").substringBefore("?")

        if (isMovie) {
            val updatedAnime = if (fetchDetails) {
                try {
                    val response = client.newCall(GET("$baseUrl/api/movie/$id", headers)).execute()
                    response.parseAs<MovieDetailsDto>(json).toSAnime(anime.url)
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
            client.newCall(GET("$baseUrl/api/tv/$id", headers)).execute().parseAs<TvDetailsDto>(json)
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
        val episodeList = try {
            val seasons = tvDetails?.seasons ?: emptyList()
            val validSeasons = seasons.filter {
                val sNum = it.season_number ?: 0
                sNum > 0 && (it.episode_count ?: 0) > 0
            }.ifEmpty {
                seasons.filter { (it.episode_count ?: 0) > 0 }
            }

            coroutineScope {
                validSeasons.map { season ->
                    async(Dispatchers.IO) {
                        val seasonNum = season.season_number ?: 1
                        val count = season.episode_count ?: 1
                        val loaded = try {
                            val seasonRes = client.newCall(GET("$baseUrl/api/tv/$id/season/$seasonNum", headers)).execute()
                            val seasonDetails = seasonRes.parseAs<SeasonDetailsDto>(json)
                            val eps = seasonDetails.episodes ?: emptyList()
                            eps.map { ep ->
                                val epNum = ep.episode_number ?: 1
                                SEpisode.create().apply {
                                    name = "S$seasonNum E$epNum - ${ep.name ?: "Episode $epNum"}"
                                    episode_number = epNum.toFloat()
                                    date_upload = parseDate(ep.air_date)
                                    url = "/tv/$id?season=$seasonNum&episode=$epNum"
                                    scanlator = "Season $seasonNum"
                                }
                            }
                        } catch (_: Exception) {
                            emptyList()
                        }

                        if (loaded.isNotEmpty()) {
                            loaded
                        } else if (count > 0) {
                            (1..count).map { epNum ->
                                SEpisode.create().apply {
                                    name = "S$seasonNum E$epNum - Episode $epNum"
                                    episode_number = epNum.toFloat()
                                    url = "/tv/$id?season=$seasonNum&episode=$epNum"
                                    scanlator = "Season $seasonNum"
                                }
                            }
                        } else {
                            emptyList()
                        }
                    }
                }.awaitAll().flatten()
            }
        } catch (_: Exception) {
            return listOf(
                SEpisode.create().apply {
                    name = "Full Movie / Episode 1"
                    episode_number = 1.0f
                    url = "/movie/$id"
                },
            )
        }

        if (episodeList.isEmpty()) {
            return listOf(
                SEpisode.create().apply {
                    name = "Episode 1"
                    episode_number = 1.0f
                    url = "/tv/$id?season=1&episode=1"
                },
            )
        }

        return episodeList.distinctBy { it.url }.reversed()
    }

    // ============================ Video Links =============================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val isMovie = episode.url.contains("movie")
        val id = if (isMovie) {
            episode.url.substringAfterLast("/").substringBefore("?")
        } else {
            episode.url.substringAfter("/tv/").substringBefore("?")
        }

        val parsedUri = Uri.parse("https://dummy.com${episode.url}")
        val season = parsedUri.getQueryParameter("season") ?: "1"
        val ep = parsedUri.getQueryParameter("episode") ?: "1"
        val path = if (isMovie) "movie/$id" else "tv/$id/$season/$ep"

        val hosters = mutableListOf<Hoster>()

        // 1. Direct Vidrock Sub-Servers (Nova, Atlas, Astra, Orion, etc.)
        val serverMap = fetchVidrockServers(path)?.second
        serverMap?.forEach { (serverName, dto) ->
            if (dto != null && !dto.url.isNullOrBlank()) {
                val lang = dto.language ?: ""
                val langSuffix = if (lang.isNotBlank() && !lang.equals("English", true)) " [$lang]" else ""
                val label = when (serverName) {
                    "Nova" -> "Vidrock (Nova)"
                    "Atlas" -> "Vidrock (Atlas)"
                    "Astra" -> "Vidrock (Astra)"
                    "Orion" -> "Vidrock (Orion)"
                    "Luna" -> "Vidrock (Luna)"
                    "Lyra" -> "Vidrock (Lyra)"
                    "Vega" -> "Vidrock (Vega)"
                    else -> "Vidrock ($serverName$langSuffix)"
                }
                hosters.add(Hoster(hosterName = label, hosterUrl = "vidrock:$serverName:$path"))
            }
        }

        // 2. 1waves (formerly 1shows) Embedded Site Providers
        try {
            val siteOrigin = baseUrl.trimEnd('/')
            val providerHeaders = super.headersBuilder()
                .set("Referer", "$siteOrigin/")
                .set("Origin", siteOrigin)
                .set("Accept", "application/json, text/plain, */*")
                .build()
            val req = GET("https://api.viduki.net/embed_providers?site=1waves", providerHeaders)
            network.client.newCall(req).execute().use { res ->
                if (res.isSuccessful) {
                    val dto = res.parseAs<EmbedProvidersResponseDto>(json)
                    dto.providers?.forEach { p ->
                        val template = if (isMovie) p.movie else p.tv
                        val targetUrl = template
                            ?.replace("{id}", id)
                            ?.replace("{s}", season)
                            ?.replace("{e}", ep)
                            ?: return@forEach
                        val baseLabel = p.label ?: p.id ?: "Server"
                        val serviceTag = when {
                            targetUrl.contains("vidrock", ignoreCase = true) -> "Vidrock"
                            targetUrl.contains("vidfast", ignoreCase = true) -> "VidFast"
                            targetUrl.contains("vidlink", ignoreCase = true) -> "VidLink"
                            targetUrl.contains("vidy.st", ignoreCase = true) -> "Vidy"
                            targetUrl.contains("viduki.net", ignoreCase = true) -> "Viduki"
                            targetUrl.contains("vidzee", ignoreCase = true) -> "Vidzee"
                            else -> ""
                        }
                        if (serviceTag != "Vidrock" && serviceTag != "Vidzee") {
                            val label = if (serviceTag.isNotEmpty() && !baseLabel.contains(serviceTag, ignoreCase = true)) {
                                "$baseLabel ($serviceTag)"
                            } else {
                                baseLabel
                            }
                            hosters.add(Hoster(hosterName = label, hosterUrl = targetUrl))
                        }
                    }
                }
            }
        } catch (_: Exception) {}

        // Fallbacks if discovery was empty
        if (hosters.isEmpty()) {
            hosters.add(Hoster(hosterName = "Vidrock (Nova)", hosterUrl = "vidrock:Nova:$path"))
            hosters.add(Hoster(hosterName = "Vidrock (Atlas)", hosterUrl = "vidrock:Atlas:$path"))
            hosters.add(Hoster(hosterName = "Vidrock (Astra)", hosterUrl = "vidrock:Astra:$path"))
            hosters.add(Hoster(hosterName = "Main 3 (VidFast)", hosterUrl = "https://vidfast.vc/$path"))
            hosters.add(Hoster(hosterName = "Main 4 (VidLink)", hosterUrl = "https://vidlink.pro/$path"))
            hosters.add(Hoster(hosterName = "Main 2 (Viduki)", hosterUrl = "https://www.viduki.net/1/$path"))
        }

        return orderHostersByPref(hosters.distinctBy { it.hosterUrl })
    }

    private fun orderHostersByPref(hosters: List<Hoster>): List<Hoster> {
        val prefServer = preferences.getString(PREF_HOSTER_KEY, PREF_HOSTER_DEFAULT) ?: PREF_HOSTER_DEFAULT
        return hosters.sortedByDescending { it.hosterName.contains(prefServer, ignoreCase = true) }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val rawUrl = hoster.hosterUrl
        val subTracks = mutableListOf<Track>()

        val path = when {
            rawUrl.startsWith("vidrock:") -> rawUrl.substringAfter(":").substringAfter(":")
            rawUrl.startsWith("moviesapi:") -> rawUrl.removePrefix("moviesapi:")
            rawUrl.contains("/movie/") -> "movie/" + rawUrl.substringAfter("/movie/").substringBefore("?")
            rawUrl.contains("/tv/") -> "tv/" + rawUrl.substringAfter("/tv/").substringBefore("?")
            else -> ""
        }

        val isMovie = path.startsWith("movie")
        val id = when {
            path.startsWith("movie/") -> path.substringAfter("movie/").substringBefore("/")
            path.startsWith("tv/") -> path.substringAfter("tv/").substringBefore("/")
            else -> ""
        }
        val season = if (!isMovie && path.startsWith("tv/")) {
            path.split("/").getOrNull(1) ?: "1"
        } else {
            "1"
        }
        val ep = if (!isMovie && path.startsWith("tv/")) {
            path.split("/").getOrNull(2) ?: "1"
        } else {
            "1"
        }
        val subPath = if (isMovie) "movie/$id" else "tv/$id/$season/$ep"

        // Multi-source Subtitle Resolution
        if (id.isNotBlank()) {
            val subHeaders = super.headersBuilder()
                .set("Referer", "https://vidrock.net/")
                .build()

            // 1. SubVdrk
            try {
                val subReq = GET("https://sub.vdrk.site/v2/$subPath", subHeaders)
                network.client.newCall(subReq).execute().use { subRes ->
                    if (subRes.isSuccessful) {
                        val subList = subRes.parseAs<List<SubtitleDto>>(json)
                        subList.forEach { sub ->
                            val subUrl = sub.file ?: sub.url
                            val subLabel = sub.display ?: sub.label ?: sub.language ?: "Subtitle"
                            if (!subUrl.isNullOrBlank()) {
                                subTracks.add(Track(subUrl, subLabel))
                            }
                        }
                    }
                }
            } catch (_: Exception) {}

            // 2. Wyzie
            try {
                val wyzieUrl = if (isMovie) {
                    "https://vidfast.vc/wyzie?id=$id"
                } else {
                    "https://vidfast.vc/wyzie?id=$id&season=$season&episode=$ep"
                }
                val wyzieHeaders = super.headersBuilder()
                    .set("Referer", "https://vidfast.vc/")
                    .build()
                val subReq = GET(wyzieUrl, wyzieHeaders)
                network.client.newCall(subReq).execute().use { subRes ->
                    if (subRes.isSuccessful) {
                        val subList = subRes.parseAs<List<SubtitleDto>>(json)
                        subList.forEach { sub ->
                            val subUrl = sub.url ?: sub.file
                            val subLabel = sub.display ?: sub.label ?: sub.language ?: "Subtitle"
                            if (!subUrl.isNullOrBlank()) {
                                subTracks.add(Track(subUrl, subLabel))
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        val videoList = mutableListOf<Video>()

        when {
            // Specific Vidrock Server
            rawUrl.startsWith("vidrock:") -> {
                val parts = rawUrl.removePrefix("vidrock:").split(":", limit = 2)
                val targetServer = parts.getOrNull(0) ?: "Nova"
                val vPath = parts.getOrNull(1) ?: ""
                videoList.addAll(extractSingleVidrock(targetServer, vPath, subTracks))
            }

            // MoviesAPI
            rawUrl.startsWith("moviesapi:") -> {
                val vPath = rawUrl.removePrefix("moviesapi:")
                videoList.addAll(extractMoviesApi(vPath, subTracks))
            }

            // VidFast
            rawUrl.contains("vidfast", ignoreCase = true) -> {
                videoList.addAll(extractVidfastVideos(hoster, subTracks))
            }

            // Generic fallback (VidLink, Viduki, Vidy)
            else -> {
                videoList.addAll(extractGenericVideos(hoster, subTracks))
            }
        }

        val distinctSubs = subTracks.distinctBy { it.url }
        val finalVideos = videoList.map { v ->
            Video(
                videoUrl = v.videoUrl,
                videoTitle = v.videoTitle,
                headers = v.headers,
                audioTracks = v.audioTracks,
                subtitleTracks = (v.subtitleTracks.orEmpty() + distinctSubs).distinctBy { it.url },
            )
        }

        return m3u8Integration.processVideoList(finalVideos).sort()
    }

    // ============================ Provider: Vidrock ========================
    private fun fetchVidrockServers(vPath: String): Pair<String, Map<String, VidrockServerDto?>>? {
        for (h in VIDROCK_HOSTS) {
            try {
                val reqHeaders = super.headersBuilder()
                    .set("Referer", "https://$h/")
                    .set("Origin", "https://$h")
                    .build()
                val apiReq = GET("https://$h/api/$vPath", reqHeaders)
                network.client.newCall(apiReq).execute().use { apiRes ->
                    if (apiRes.isSuccessful) {
                        val contentType = apiRes.header("Content-Type").orEmpty()
                        if (contentType.contains("json", ignoreCase = true) || contentType.isBlank()) {
                            val map = apiRes.parseAs<Map<String, VidrockServerDto?>>(json)
                            if (map.values.any { it?.url?.isNotBlank() == true }) {
                                return h to map
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
        }
        return null
    }

    private suspend fun extractSingleVidrock(serverName: String, vPath: String, subTracks: List<Track>): List<Video> {
        val (activeHost, serverMap) = fetchVidrockServers(vPath) ?: return emptyList()
        val vidrockHeaders = super.headersBuilder()
            .set("Referer", "https://$activeHost/")
            .set("Origin", "https://$activeHost")
            .build()

        val serverDto = serverMap[serverName] ?: serverMap.values.firstOrNull { it?.url?.isNotBlank() == true } ?: return emptyList()
        val encUrl = serverDto.url ?: return emptyList()
        val streamUrl = decryptVidrock(encUrl)
        if (streamUrl.isBlank()) return emptyList()

        val lang = serverDto.language ?: ""
        val langSuffix = if (lang.isNotBlank() && !lang.equals("English", true)) " [$lang]" else ""
        val prefix = "$serverName$langSuffix - "

        return try {
            when {
                streamUrl.contains(".m3u8", ignoreCase = true) || serverDto.type.equals("hls", ignoreCase = true) -> {
                    val extracted = playlistUtils.extractFromHls(
                        playlistUrl = streamUrl,
                        referer = "https://$activeHost/",
                        masterHeaders = vidrockHeaders,
                        videoHeaders = vidrockHeaders,
                        videoNameGen = { q -> "$prefix$q" },
                        subtitleList = subTracks,
                    )
                    if (extracted.isNotEmpty()) {
                        extracted
                    } else {
                        listOf(
                            Video(
                                videoUrl = streamUrl,
                                videoTitle = "$prefix Direct Stream",
                                headers = vidrockHeaders,
                                subtitleTracks = subTracks,
                            ),
                        )
                    }
                }

                serverName.equals("Astra", ignoreCase = true) -> {
                    network.client.newCall(GET(streamUrl, vidrockHeaders)).execute().use { astraRes ->
                        val astraItems = astraRes.parseAs<List<AstraItemDto>>(json)
                        astraItems.mapNotNull { item ->
                            if (!item.url.isNullOrBlank()) {
                                val res = item.resolution ?: 720
                                Video(
                                    videoUrl = item.url,
                                    videoTitle = "$prefix${res}p (MP4)",
                                    headers = vidrockHeaders,
                                    subtitleTracks = subTracks,
                                )
                            } else {
                                null
                            }
                        }
                    }
                }

                else -> {
                    listOf(
                        Video(
                            videoUrl = streamUrl,
                            videoTitle = "$prefix Direct Stream",
                            headers = vidrockHeaders,
                            subtitleTracks = subTracks,
                        ),
                    )
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ============================ Provider: MoviesAPI ========================
    private suspend fun extractMoviesApi(vPath: String, subTracks: List<Track>): List<Video> {
        val apiHeaders = super.headersBuilder()
            .set("Referer", "https://moviesapi.to/")
            .set("Origin", "https://moviesapi.to")
            .set("x-player-key", "3a67e8866ae1d2bb9e81fe7f73315a56eb3bdf5e3e755c7554c8be6910aa6b13")
            .build()

        return try {
            val req = GET("https://moviesapi.to/api/vidora/v1/$vPath", apiHeaders)
            val res = network.client.newCall(req).execute()
            if (!res.isSuccessful) return emptyList()
            val dto = res.parseAs<VidoraResponseDto>(json)
            val streamUrl = dto.sources?.firstOrNull()?.url ?: return emptyList()

            val streamHeaders = super.headersBuilder()
                .set("Referer", "https://moviesapi.to/")
                .build()

            playlistUtils.extractFromHls(
                playlistUrl = streamUrl,
                referer = "https://moviesapi.to/",
                masterHeaders = streamHeaders,
                videoHeaders = streamHeaders,
                videoNameGen = { q -> "MoviesAPI - $q" },
                subtitleList = subTracks,
            )
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ============================ Provider: VidFast ========================
    private suspend fun extractVidfastVideos(hoster: Hoster, subTracks: List<Track>): List<Video> {
        var embedUrl = hoster.hosterUrl
        if (embedUrl.contains("vidfast.pro")) {
            embedUrl = embedUrl.replace("vidfast.pro", "vidfast.vc")
        }
        val embedUri = Uri.parse(embedUrl)
        val embedHost = embedUri.host ?: "vidfast.vc"

        val siteOrigin = baseUrl.trimEnd('/')
        val embedHeaders = super.headersBuilder()
            .set("Referer", "$siteOrigin/")
            .set("Origin", siteOrigin)
            .build()

        val videoHeaders = super.headersBuilder()
            .set("Referer", "https://$embedHost/")
            .set("Origin", "https://$embedHost")
            .build()

        return try {
            val videos = universalExtractor.videosFromUrl(embedUrl, embedHeaders, prefix = hoster.hosterName)
            videos.map { v ->
                Video(
                    videoUrl = v.videoUrl,
                    videoTitle = v.videoTitle,
                    headers = videoHeaders,
                    audioTracks = v.audioTracks,
                    subtitleTracks = (v.subtitleTracks.orEmpty() + subTracks).distinctBy { it.url },
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    // ============================ Generic Extractor ========================
    private suspend fun extractGenericVideos(hoster: Hoster, subTracks: List<Track>): List<Video> {
        var embedUrl = hoster.hosterUrl
        if (embedUrl.contains("vidy.st") && !embedUrl.contains("www.vidy.st")) {
            embedUrl = embedUrl.replace("vidy.st", "www.vidy.st")
        }
        val embedUri = Uri.parse(embedUrl)
        val embedHost = embedUri.host ?: "1waves.gd"

        val siteOrigin = baseUrl.trimEnd('/')
        val embedHeaders = super.headersBuilder()
            .set("Referer", "$siteOrigin/")
            .set("Origin", siteOrigin)
            .build()

        val videoHeaders = super.headersBuilder()
            .set("Referer", "https://$embedHost/")
            .set("Origin", "https://$embedHost")
            .build()

        return try {
            val videos = universalExtractor.videosFromUrl(embedUrl, embedHeaders, prefix = hoster.hosterName)
            videos.map { v ->
                Video(
                    videoUrl = v.videoUrl,
                    videoTitle = v.videoTitle,
                    headers = videoHeaders,
                    audioTracks = v.audioTracks,
                    subtitleTracks = (v.subtitleTracks.orEmpty() + subTracks).distinctBy { it.url },
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun List<Video>.sort(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT)
        val hoster = preferences.getString(PREF_HOSTER_KEY, PREF_HOSTER_DEFAULT)

        return sortedWith(
            compareByDescending<Video> { hoster != null && it.videoTitle.contains(hoster, ignoreCase = true) }
                .thenByDescending { quality != null && it.videoTitle.contains(quality, ignoreCase = true) },
        )
    }

    private fun decryptVidrock(b64url: String): String {
        return runCatching {
            val decoded = Base64.decode(b64url, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            if (decoded.size < 28) return ""
            val iv = decoded.copyOfRange(0, 12)
            val ciphertextAndTag = decoded.copyOfRange(12, decoded.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            val keySpec = SecretKeySpec(VIDROCK_AES_KEY, "AES")
            val gcmSpec = GCMParameterSpec(128, iv)
            cipher.init(Cipher.DECRYPT_MODE, keySpec, gcmSpec)
            val plaintext = cipher.doFinal(ciphertextAndTag)
            String(plaintext, Charsets.UTF_8)
        }.getOrDefault("")
    }

    // ============================= Preferences ============================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_HOSTER_KEY,
            title = "Preferred Server",
            entries = listOf(
                "Vidrock (Nova)",
                "Vidrock (Atlas)",
                "Vidrock (Astra)",
                "VidFast",
                "VidLink",
                "Viduki",
                "Vidy",
            ),
            entryValues = listOf(
                "Nova",
                "Atlas",
                "Astra",
                "VidFast",
                "VidLink",
                "Viduki",
                "Vidy",
            ),
            default = PREF_HOSTER_DEFAULT,
            summary = "%s",
        )

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred Quality",
            entries = listOf("1080p", "720p", "480p", "360p", "Auto"),
            entryValues = listOf("1080", "720", "480", "360", "Auto"),
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
    }

    private fun parseDate(dateStr: String?): Long {
        if (dateStr.isNullOrBlank()) return 0L
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(dateStr)?.time ?: 0L
        }.getOrDefault(0L)
    }

    companion object {
        private const val PREF_HOSTER_KEY = "preferred_hoster"
        private const val PREF_HOSTER_DEFAULT = "Nova"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"

        private val VIDROCK_HOSTS = listOf("vidrock.net", "vidrock.to", "vidrock.ru")

        private val VIDZEE_RC4_KEY = "e4f9b27d8c1a6ef5037db98ac54e21f0b9d6c3a781fe42ad65c0e9b73f148a2d"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        private val VIDROCK_AES_KEY = "7f3e9c2a8b5d1f4e6a9c3b7d2e5f8a1c4b6d9e2f5a8c1b4d7e9f2a5c8b1d4e7f"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}

// ==============================================================================
// Null-Safe DTO Data Classes (v16 Compliant)
// ==============================================================================

@Serializable
data class SearchResponseDto(
    val page: Int? = null,
    val results: List<MediaItemDto>? = null,
    val total_pages: Int? = null,
    val total_results: Int? = null,
)

@Serializable
data class MediaItemDto(
    val id: Long? = null,
    val title: String? = null,
    val name: String? = null,
    val overview: String? = null,
    val poster_path: String? = null,
    val backdrop_path: String? = null,
    val media_type: String? = null,
    val first_air_date: String? = null,
    val release_date: String? = null,
    val vote_average: Double? = null,
) {
    fun toSAnime(): SAnime? {
        val itemId = id ?: return null
        val itemTitle = title ?: name ?: return null
        val type = media_type?.lowercase() ?: if (first_air_date != null || name != null) "tv" else "movie"
        return SAnime.create().apply {
            this.title = itemTitle
            this.url = "/$type/$itemId"
            this.thumbnail_url = poster_path?.let { "https://image.tmdb.org/t/p/w500$it" }
            this.description = overview
            this.status = SAnime.UNKNOWN
        }
    }
}

@Serializable
data class MovieDetailsDto(
    val id: Long? = null,
    val title: String? = null,
    val overview: String? = null,
    val poster_path: String? = null,
    val backdrop_path: String? = null,
    val release_date: String? = null,
    val status: String? = null,
    val genres: List<GenreDto>? = null,
    val production_companies: List<CompanyDto>? = null,
) {
    fun toSAnime(fallbackUrl: String): SAnime = SAnime.create().apply {
        this.title = this@MovieDetailsDto.title ?: ""
        this.url = fallbackUrl
        this.thumbnail_url = poster_path?.let { "https://image.tmdb.org/t/p/w500$it" }
        this.description = overview
        this.genre = genres?.mapNotNull { it.name }?.joinToString()
        this.author = production_companies?.mapNotNull { it.name }?.joinToString()
        this.status = when (this@MovieDetailsDto.status?.lowercase()) {
            "released" -> SAnime.COMPLETED
            "in production", "planned" -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
        this.fetch_type = FetchType.Episodes
    }
}

@Serializable
data class TvDetailsDto(
    val id: Long? = null,
    val name: String? = null,
    val overview: String? = null,
    val poster_path: String? = null,
    val backdrop_path: String? = null,
    val first_air_date: String? = null,
    val status: String? = null,
    val genres: List<GenreDto>? = null,
    val production_companies: List<CompanyDto>? = null,
    val seasons: List<SeasonDto>? = null,
) {
    fun toSAnime(fallbackUrl: String): SAnime = SAnime.create().apply {
        this.title = this@TvDetailsDto.name ?: ""
        this.url = fallbackUrl
        this.thumbnail_url = poster_path?.let { "https://image.tmdb.org/t/p/w500$it" }
        this.description = overview
        this.genre = genres?.mapNotNull { it.name }?.joinToString()
        this.author = production_companies?.mapNotNull { it.name }?.joinToString()
        this.status = when (this@TvDetailsDto.status?.lowercase()) {
            "returning series", "in production" -> SAnime.ONGOING
            "ended", "canceled" -> SAnime.COMPLETED
            else -> SAnime.UNKNOWN
        }
        this.fetch_type = FetchType.Episodes
    }
}

@Serializable
data class SeasonDto(
    val id: Long? = null,
    val season_number: Int? = null,
    val name: String? = null,
    val episode_count: Int? = null,
    val air_date: String? = null,
    val poster_path: String? = null,
)

@Serializable
data class SeasonDetailsDto(
    val id: String? = null,
    val season_number: Int? = null,
    val episodes: List<EpisodeItemDto>? = null,
)

@Serializable
data class EpisodeItemDto(
    val id: Long? = null,
    val season_number: Int? = null,
    val episode_number: Int? = null,
    val name: String? = null,
    val overview: String? = null,
    val air_date: String? = null,
    val still_path: String? = null,
    val vote_average: Double? = null,
)

@Serializable
data class GenreDto(
    val id: Int? = null,
    val name: String? = null,
)

@Serializable
data class CompanyDto(
    val id: Int? = null,
    val name: String? = null,
)

@Serializable
data class EmbedProvidersResponseDto(
    val site: String? = null,
    val resetVersion: Int? = null,
    val providers: List<EmbedProviderItemDto>? = null,
)

@Serializable
data class EmbedProviderItemDto(
    val id: String? = null,
    val label: String? = null,
    val movie: String? = null,
    val tv: String? = null,
)

@Serializable
data class SubtitleDto(
    val label: String? = null,
    val language: String? = null,
    val display: String? = null,
    val file: String? = null,
    val url: String? = null,
)

@Serializable
data class VidzeePayloadDto(
    val c: String? = null,
)

@Serializable
data class VidzeeStreamDto(
    val url: String? = null,
    val language: String? = null,
)

@Serializable
data class VidrockServerDto(
    val url: String? = null,
    val type: String? = null,
    val language: String? = null,
    val flag: String? = null,
)

@Serializable
data class AstraItemDto(
    val resolution: Int? = null,
    val url: String? = null,
)

@Serializable
data class VidoraResponseDto(
    val result: Boolean? = null,
    val sources: List<VidoraSourceDto>? = null,
)

@Serializable
data class VidoraSourceDto(
    val url: String? = null,
    val source: String? = null,
)
