package eu.kanade.tachiyomi.animeextension.en.animenexus

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.episodemetadatafetcher.EpisodeMetadataFetcher
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Response
import uy.kohesive.injekt.injectLazy
import java.util.concurrent.TimeUnit

@Source
abstract class AnimeNexus :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val json: Json by injectLazy()

    private val preferences by getPreferencesLazy()

    private val metadataFetcher by lazy {
        EpisodeMetadataFetcher(client, json)
    }

    private val streamInterceptor by lazy {
        AnimeNexusStreamInterceptor(
            baseUrl = baseUrl,
            json = json,
            cookieJar = network.client.cookieJar,
            baseHeaders = { headers },
            prefetchPercent = {
                preferences.getString(PREF_PREFETCH_KEY, PREF_PREFETCH_DEFAULT)?.toIntOrNull() ?: 10
            },
        )
    }

    override val streamInterceptors: List<StreamInterceptor>
        get() = listOf(streamInterceptor)

    // Stream API returns 403 when the inline Turnstile widget on anime.nexus hasn't been solved yet.
    // Use a fresh client sharing cookies so the app's (possibly R8-obfuscated) CloudflareInterceptor
    // never intercepts this call and stalls 30s loading the JSON API URL.
    private val streamClient by lazy {
        OkHttpClient.Builder()
            .cookieJar(client.cookieJar)
            .connectionPool(client.connectionPool)
            .dns(client.dns)
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Origin", baseUrl)
        .add("Referer", "$baseUrl/")
        .add("Accept", "application/json, text/plain, */*")

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        val apiUrl = "$API_BASE/api/anime/discover".toHttpUrl().newBuilder()
            .addQueryParameter("sort", "popular")
            .addQueryParameter("period", "all")
            .addQueryParameter("page", page.toString())
            .addQueryParameter("perPage", PAGE_SIZE.toString())
            .addQueryParameter("includes[]", "poster")
            .addQueryParameter("includes[]", "genres")
            .build()

        client.newCall(GET(apiUrl.toString(), headers)).awaitSuccess().use { response ->
            parseAnimeList(response)
        }
    }

    // ============================== Latest ================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        val audioPref = preferences.getString(PREF_LATEST_AUDIO_KEY, PREF_LATEST_AUDIO_DEFAULT) ?: "all"
        val urlBuilder = "$API_BASE/api/anime/latest/all".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("perPage", PAGE_SIZE.toString())

        if (audioPref != "all") {
            urlBuilder.addQueryParameter("audio", audioPref)
        }

        client.newCall(GET(urlBuilder.build().toString(), headers)).awaitSuccess().use { response ->
            parseAnimeList(response)
        }
    }

    // ============================== Search ================================

    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isNotEmpty()) {
            val apiUrl = "$API_BASE/api/anime/shows".toHttpUrl().newBuilder()
                .addQueryParameter("search", trimmed)
                .addQueryParameter("page", page.toString())
                .addQueryParameter("perPage", PAGE_SIZE.toString())
                .addQueryParameter("includes[]", "poster")
                .addQueryParameter("includes[]", "genres")
                .build()

            return@withContext client.newCall(GET(apiUrl.toString(), headers)).awaitSuccess().use { response ->
                parseAnimeList(response)
            }
        }

        var sort = "popular"
        var period = "all"
        var audio = "all"
        filters.forEach { filter ->
            when (filter) {
                is SortFilter -> sort = filter.toQueryValue()
                is PeriodFilter -> period = filter.toQueryValue()
                is AudioFilter -> audio = filter.toQueryValue()
                else -> {}
            }
        }

        if (audio != "all") {
            val url = "$API_BASE/api/anime/latest/all".toHttpUrl().newBuilder()
                .addQueryParameter("page", page.toString())
                .addQueryParameter("perPage", PAGE_SIZE.toString())
                .addQueryParameter("audio", audio)
                .build()
            return@withContext client.newCall(GET(url, headers)).awaitSuccess().use { response ->
                parseAnimeList(response)
            }
        }

        val urlBuilder = "$API_BASE/api/anime/discover".toHttpUrl().newBuilder()
            .addQueryParameter("sort", sort)
            .addQueryParameter("page", page.toString())
            .addQueryParameter("perPage", PAGE_SIZE.toString())
            .addQueryParameter("includes[]", "poster")
            .addQueryParameter("includes[]", "genres")

        if (sort == "popular") {
            urlBuilder.addQueryParameter("period", period)
        }

        client.newCall(GET(urlBuilder.build(), headers)).awaitSuccess().use { response ->
            parseAnimeList(response)
        }
    }

    override fun getFilterList(): AnimeFilterList = eu.kanade.tachiyomi.animeextension.en.animenexus.getFilterList()

    private fun parseAnimeList(response: Response): AnimesPage {
        val dto = response.parseAs<PaginatedResponseDto<AnimeSummaryDto>>()
        val animes = dto.data.mapNotNull { item ->
            val id = item.id?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val slug = item.slug?.takeIf { it.isNotBlank() } ?: id
            SAnime.create().apply {
                url = "/series/$id/$slug"
                title = item.name?.takeIf { it.isNotBlank() } ?: slug
                thumbnail_url = item.poster?.bestPoster()
                description = item.description?.takeIf { it.isNotBlank() }
                genre = item.genres?.mapNotNull { it.name?.takeIf(String::isNotBlank) }?.joinToString(", ")
                status = parseStatus(item.status)
            }
        }
        return AnimesPage(animes, dto.meta?.hasNextPage() == true)
    }

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = withContext(Dispatchers.IO) {
        if (!fetchDetails && !fetchEpisodes) {
            return@withContext SAnimeUpdate(anime, episodes)
        }

        val seriesId = extractIdFromPath(anime.url)
        val detailsDeferred = async {
            val dto = fetchDetailsDto(seriesId)
            dto to buildDetailsAnime(anime, dto)
        }
        val episodesDeferred = if (fetchEpisodes) {
            async { fetchAllEpisodes(seriesId, anime) }
        } else {
            null
        }

        val (detailsDto, builtAnime) = detailsDeferred.await()
        val finalAnime = if (fetchDetails) enrichDetails(builtAnime, detailsDto) else anime
        val finalEpisodes = if (episodesDeferred != null) {
            enrichEpisodes(finalAnime, detailsDto, episodesDeferred.await())
        } else {
            episodes
        }

        SAnimeUpdate(
            anime = finalAnime,
            episodes = finalEpisodes,
        )
    }

    private suspend fun fetchDetailsDto(seriesId: String): AnimeDetailsDto? = runCatching {
        val url = "$API_BASE/api/anime/details".toHttpUrl().newBuilder()
            .addQueryParameter("id", seriesId)
            .addQueryParameter("includes[]", "poster")
            .addQueryParameter("includes[]", "genres")
            .build()
        client.newCall(GET(url, headers)).awaitSuccess().use { response ->
            response.parseAs<DataResponseDto<AnimeDetailsDto>>().data
        }
    }.getOrNull()

    private fun buildDetailsAnime(baseAnime: SAnime, data: AnimeDetailsDto?): SAnime {
        if (data == null) return baseAnime
        val isMovie = data.type?.contains("movie", ignoreCase = true) == true
        val detailsBlock = EpisodeMetadataFetcher.formatMediaDetails(
            isMovie = isMovie,
            premiered = listOfNotNull(data.premiered, data.releaseDate?.take(4)).joinToString(" ").ifBlank { null },
            episodesCount = data.episodeCount,
            status = data.status,
            contentRating = data.parentalRating,
        )
        val linksBlock = EpisodeMetadataFetcher.formatDatabaseLinks(
            malId = data.malId?.toString(),
            anilistId = data.anilistId?.toString(),
            isMovie = isMovie,
        )
        val altTitlesBlock = data.nameAlt?.takeIf { it.isNotBlank() }?.let { alt ->
            EpisodeMetadataFetcher.formatAlternativeTitles(data.name ?: baseAnime.title, alt)
        }

        return SAnime.create().apply {
            url = baseAnime.url
            title = data.name?.takeIf { it.isNotBlank() } ?: baseAnime.title
            thumbnail_url = data.poster?.bestPoster() ?: baseAnime.thumbnail_url
            description = EpisodeMetadataFetcher.buildStructuredDescription(
                synopsis = data.description?.takeIf { it.isNotBlank() } ?: baseAnime.description,
                altTitlesBlock = altTitlesBlock,
                detailsBlock = detailsBlock,
                linksBlock = linksBlock,
            )
            genre = data.genres?.mapNotNull { it.name?.takeIf(String::isNotBlank) }?.joinToString(", ") ?: baseAnime.genre
            status = parseStatus(data.status)
            author = data.type
            initialized = true
        }
    }

    private suspend fun enrichDetails(details: SAnime, dto: AnimeDetailsDto?): SAnime {
        val useMetadataDescription = preferences.getBoolean(
            PREF_FETCH_DESCRIPTION_KEY,
            PREF_FETCH_DESCRIPTION_DEFAULT,
        )
        if (!useMetadataDescription) return details

        runCatching {
            val meta = metadataFetcher.fetchAnimeMetadata(details.title) ?: return details
            val existingDesc = details.description ?: ""
            val separator = "\n\n---\n\n"
            val existingStructuredBlock = if (existingDesc.contains(separator)) {
                existingDesc.substringAfter(separator)
            } else {
                null
            }

            val altTitles = buildList {
                dto?.nameAlt?.takeIf { it.isNotBlank() }?.let(::add)
                addAll(meta.altTitles)
            }
            val altTitlesBlock = if (altTitles.isNotEmpty()) {
                EpisodeMetadataFetcher.formatAlternativeTitles(details.title, *altTitles.distinct().toTypedArray())
            } else {
                null
            }

            val isMovie = dto?.type?.contains("movie", ignoreCase = true) == true
            val linksBlock = EpisodeMetadataFetcher.formatDatabaseLinks(
                malId = dto?.malId?.toString() ?: meta.malId,
                anilistId = dto?.anilistId?.toString() ?: meta.anilistId,
                imdbId = meta.imdbId,
                tmdbId = meta.tmdbId,
                tvdbId = meta.tvdbId,
                anidbId = meta.anidbId,
                isMovie = isMovie,
            )

            val synopsis = meta.synopsis?.takeIf { it.isNotBlank() }
                ?: dto?.description?.takeIf { it.isNotBlank() }
                ?: existingDesc.substringBefore(separator).takeIf { it.isNotBlank() }

            details.description = EpisodeMetadataFetcher.buildStructuredDescription(
                synopsis = synopsis,
                bannerUrl = meta.bannerUrl,
                altTitlesBlock = altTitlesBlock,
                detailsBlock = existingStructuredBlock,
                linksBlock = linksBlock,
            )
        }

        return details
    }

    // =========================== Related Anime ============================

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> = withContext(Dispatchers.IO) {
        val seriesId = extractIdFromPath(anime.url)
        val apiUrl = "$API_BASE/api/anime/details/related".toHttpUrl().newBuilder()
            .addQueryParameter("id", seriesId)
            .addQueryParameter("includes[]", "poster")
            .build()

        val items = runCatching {
            client.newCall(GET(apiUrl.toString(), headers)).awaitSuccess().use { response ->
                response.parseAs<PaginatedResponseDto<AnimeSummaryDto>>().data
            }
        }.getOrDefault(emptyList())

        val animes = items.mapNotNull { item ->
            val id = item.id?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val slug = item.slug?.takeIf { it.isNotBlank() } ?: id
            SAnime.create().apply {
                this.url = "/series/$id/$slug"
                title = item.name?.takeIf { it.isNotBlank() } ?: slug
                thumbnail_url = item.poster?.bestPoster()
            }
        }
        if (animes.isEmpty()) emptyList() else listOf(Related("Related", animes))
    }

    // ============================== Episodes ==============================

    private suspend fun fetchAllEpisodes(seriesId: String, anime: SAnime): List<SEpisode> {
        val collected = mutableListOf<SEpisode>()
        var page = 1
        var lastPage = 1

        do {
            val apiUrl = "$API_BASE/api/anime/details/episodes".toHttpUrl().newBuilder()
                .addQueryParameter("id", seriesId)
                .addQueryParameter("page", page.toString())
                .addQueryParameter("perPage", EPISODES_PER_PAGE.toString())
                .addQueryParameter("order", "desc")
                .build()

            val responseDto = client.newCall(GET(apiUrl.toString(), headers)).awaitSuccess().use { response ->
                response.parseAs<PaginatedResponseDto<EpisodeDto>>()
            }

            lastPage = responseDto.meta?.lastPage ?: page
            responseDto.data.forEach { ep ->
                val epId = ep.id?.takeIf { it.isNotBlank() } ?: return@forEach
                val epSlug = ep.slug?.takeIf { it.isNotBlank() } ?: epId
                val num = ep.number ?: 0f
                val formattedNum = if (num % 1f == 0f) num.toInt().toString() else num.toString()
                val rawTitle = ep.title?.trim()?.takeIf { it.isNotEmpty() }
                val tags = buildList {
                    if (ep.isFiller == 1) add("Filler")
                    if (ep.isRecap == 1) add("Recap")
                }
                val suffix = if (tags.isNotEmpty()) " (${tags.joinToString(", ")})" else ""
                val audioTag = ep.videoMeta?.audioLanguages?.takeIf { it.isNotEmpty() }?.let { langs ->
                    val hasJpn = langs.any { it.equals("jpn", ignoreCase = true) || it.equals("ja", ignoreCase = true) }
                    val hasEng = langs.any { it.equals("eng", ignoreCase = true) || it.equals("en", ignoreCase = true) }
                    when {
                        hasJpn && hasEng -> "Sub/Dub"
                        hasEng -> "Dub"
                        hasJpn -> "Sub"
                        else -> null
                    }
                }

                collected.add(
                    SEpisode.create().apply {
                        this.url = "/watch/$epId/$epSlug"
                        episode_number = num
                        name = if (rawTitle != null) {
                            "Episode $formattedNum - $rawTitle$suffix"
                        } else {
                            "Episode $formattedNum$suffix"
                        }
                        // Always use the website's own episode thumbnail.
                        preview_url = ep.image?.bestEpisodeThumbnail() ?: anime.thumbnail_url
                        scanlator = audioTag
                    },
                )
            }
            page++
        } while (page <= lastPage && page <= MAX_EPISODE_PAGES)

        return collected
    }

    private suspend fun enrichEpisodes(
        anime: SAnime,
        detailsDto: AnimeDetailsDto?,
        episodes: List<SEpisode>,
    ): List<SEpisode> {
        val fetchSummaries = preferences.getBoolean(
            PREF_FETCH_EPISODE_SUMMARIES_KEY,
            PREF_FETCH_EPISODE_SUMMARIES_DEFAULT,
        )
        if (!fetchSummaries || episodes.isEmpty()) return episodes

        val malId = detailsDto?.malId?.toString().orEmpty()
        return runCatching {
            val metadataMap = metadataFetcher.fetch(
                malId = malId,
                animeTitle = anime.title,
                fallbackThumbnailUrl = anime.thumbnail_url,
            )
            if (metadataMap.isEmpty()) return episodes

            episodes.map { episode ->
                val num = episode.episode_number.toInt()
                val meta = metadataMap[num] ?: return@map episode
                episode.apply {
                    if (!meta.description.isNullOrBlank()) {
                        summary = meta.description
                    }
                    // Only fall back to metadata thumbnail if website provided none.
                    if (preview_url.isNullOrBlank() && !meta.thumbnailUrl.isNullOrBlank()) {
                        preview_url = meta.thumbnailUrl
                    }
                    if (!name.contains(" - ") && !meta.title.isNullOrBlank()) {
                        name = "$name - ${meta.title}"
                    }
                }
            }
        }.getOrDefault(episodes)
    }

    // ============================== Hosters / Videos ======================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = withContext(Dispatchers.IO) {
        val videos = resolveVideos(episode.url)
        listOf(
            Hoster(
                hosterUrl = episode.url,
                hosterName = "AnimeNexus",
                videoList = videos,
                lazy = false,
            ),
        )
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        if (hoster.videoList?.isNotEmpty() == true) {
            hoster.videoList!!
        } else {
            resolveVideos(hoster.hosterUrl)
        }
    }

    private fun resolveVideos(watchPath: String): List<Video> {
        val episodeId = extractIdFromPath(watchPath)
        val url = "$API_BASE/api/anime/details/episode/stream".toHttpUrl().newBuilder()
            .addQueryParameter("id", episodeId)
            .addQueryParameter("fillers", "true")
            .addQueryParameter("recaps", "true")
            .build()

        val watchUrl = if (watchPath.startsWith("http://") || watchPath.startsWith("https://")) {
            watchPath
        } else {
            "$baseUrl/${watchPath.trimStart('/')}"
        }

        var verification = InlineTurnstileHelper.VerificationResult(cleared = false)
        var response = streamClient.newCall(GET(url, headers)).execute()
        if (response.code == 403 || response.code == 503) {
            response.close()
            verification = InlineTurnstileHelper.solve(
                watchUrl = watchUrl,
                cookieJar = client.cookieJar,
                userAgent = headers["User-Agent"],
                requireTurnstileToken = true,
            )
            if (!verification.cleared) {
                throw Exception("Verification required. Open this episode in WebView to complete the challenge, then retry.")
            }
            response = streamClient.newCall(GET(url, headers)).execute()
        }
        val streamDto = response.use { res ->
            if (res.code == 403) {
                throw Exception("Verification required. Open this episode in WebView to complete the challenge, then retry.")
            }
            if (!res.isSuccessful) {
                throw Exception("Failed to load stream (HTTP ${res.code}).")
            }
            res.parseAs<DataResponseDto<StreamResponseDto>>().data
        } ?: throw Exception("No stream data returned. Try opening this episode in WebView first.")

        val hlsUrl = streamDto.hls?.takeIf { it.isNotBlank() }
            ?: throw Exception("Stream manifest missing. Open this episode in WebView to verify your session.")

        val subtitleTracks = streamDto.subtitles
            ?.mapNotNull { sub ->
                val subUrl = sub.resolvedUrl() ?: return@mapNotNull null
                Track(subUrl, sub.resolvedLabel())
            }
            ?: emptyList()

        // The website returns a scrubbing storyboard VTT URL in `streamDto.thumbnails`
        // (resolved here for players that expose a VTT preview track on `Video`).
        @Suppress("UNUSED_VARIABLE")
        val thumbnailVttUrl = streamDto.thumbnails?.takeIf { it.isNotBlank() }?.let { raw ->
            if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "$baseUrl$raw"
        }

        // prd-socket.anime.nexus validates `videoId` against the episode ID (from /watch/<episodeId>/...),
        // not the stream UUID inside data.hls.
        var sessionReady = streamInterceptor.ensureSession(
            videoId = episodeId,
            hlsUrl = hlsUrl,
            watchUrl = watchUrl,
            userAgent = verification.webViewUserAgent ?: headers["User-Agent"],
            turnstileToken = verification.turnstileToken,
            fingerprint = verification.fingerprint,
            attestationJson = verification.attestationJson,
        )
        if (!sessionReady) {
            // Clear any Cloudflare "Just a moment..." challenge first using the app's
            // isolated-world CloudflareInterceptor with proper HTML navigation headers.
            val htmlHeaders = headers.newBuilder()
                .removeAll("Origin")
                .removeAll("Referer")
                .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .build()
            runCatching { client.newCall(GET(watchUrl, htmlHeaders)).execute().close() }
                .onFailure { e -> android.util.Log.w("AnimeNexusStream", "CF pre-clear failed: ${e.message}") }

            verification = InlineTurnstileHelper.solve(
                watchUrl = watchUrl,
                cookieJar = client.cookieJar,
                userAgent = headers["User-Agent"],
                requireTurnstileToken = true,
            )
            if (!verification.cleared) {
                throw Exception("Verification required for stream. Complete the Turnstile check and retry.")
            }
            sessionReady = streamInterceptor.ensureSession(
                videoId = episodeId,
                hlsUrl = hlsUrl,
                watchUrl = watchUrl,
                userAgent = verification.webViewUserAgent ?: headers["User-Agent"],
                turnstileToken = verification.turnstileToken,
                fingerprint = verification.fingerprint,
                attestationJson = verification.attestationJson,
            )
        }
        if (!sessionReady) {
            throw Exception("Failed to authenticate stream session with AnimeNexus.")
        }

        val streamHeaders = headersBuilder()
            .set("Referer", "$baseUrl/")
            .set("Origin", baseUrl)
            .build()

        val masterPlaylist = streamInterceptor.fetchMasterPlaylist(hlsUrl)
        val expanded = if (!masterPlaylist.isNullOrBlank()) {
            parseMasterVariants(
                masterUrl = hlsUrl,
                playlistText = masterPlaylist,
                streamHeaders = streamHeaders,
                subtitleTracks = subtitleTracks,
            )
        } else {
            emptyList()
        }

        return expanded.ifEmpty {
            listOf(
                Video(
                    videoUrl = hlsUrl,
                    videoTitle = "AnimeNexus - Auto",
                    headers = streamHeaders,
                    subtitleTracks = subtitleTracks,
                ),
            )
        }
    }

    private fun parseMasterVariants(
        masterUrl: String,
        playlistText: String,
        streamHeaders: Headers,
        subtitleTracks: List<Track>,
    ): List<Video> {
        val baseHttpUrl = masterUrl.toHttpUrl()
        val lines = playlistText.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()

        data class AudioTrackInfo(val groupId: String, val label: String, val url: String)
        data class VideoVariantInfo(val label: String, val res: String?, val height: Int, val bandwidth: Long, val audioGroupId: String?, val url: String)

        val audioTracks = mutableListOf<AudioTrackInfo>()
        val videoVariants = mutableListOf<VideoVariantInfo>()

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            when {
                line.startsWith("#EXT-X-MEDIA:") && line.contains("TYPE=AUDIO") -> {
                    val uri = ATTR_URI_REGEX.find(line)?.groupValues?.get(1)
                    if (!uri.isNullOrBlank()) {
                        val groupId = ATTR_GROUP_ID_REGEX.find(line)?.groupValues?.get(1).orEmpty()
                        val name = ATTR_NAME_REGEX.find(line)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
                        val lang = ATTR_LANG_REGEX.find(line)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
                        val label = normalizeAudioLabel(name ?: lang ?: "Default")
                        val resolvedUrl = baseHttpUrl.resolve(uri)?.toString() ?: uri
                        audioTracks.add(AudioTrackInfo(groupId, label, resolvedUrl))
                    }
                }

                line.startsWith("#EXT-X-STREAM-INF:") -> {
                    val nextLine = lines.getOrNull(i + 1)
                    if (nextLine != null && !nextLine.startsWith("#")) {
                        val res = ATTR_RES_REGEX.find(line)?.groupValues?.get(1)
                        val height = res?.substringAfter('x')?.toIntOrNull() ?: 0
                        val bw = ATTR_BW_REGEX.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                        val audioGroup = ATTR_AUDIO_REGEX.find(line)?.groupValues?.get(1)
                        val qualityLabel = standardQuality(height, res)
                        val resolvedUrl = baseHttpUrl.resolve(nextLine)?.toString() ?: nextLine
                        videoVariants.add(VideoVariantInfo(qualityLabel, res, height, bw, audioGroup, resolvedUrl))
                        i++
                    }
                }
            }
            i++
        }

        if (videoVariants.isEmpty()) return emptyList()

        // Dedupe variants by resolution label keeping highest bandwidth.
        val uniqueVariants = videoVariants
            .groupBy { it.label }
            .values
            .map { group -> group.maxByOrNull { it.bandwidth }!! }

        val videos = mutableListOf<Video>()
        val seen = mutableSetOf<String>()

        if (audioTracks.isNotEmpty()) {
            uniqueVariants.forEach { variant ->
                val matchingAudio = audioTracks
                    .filter { variant.audioGroupId.isNullOrBlank() || it.groupId == variant.audioGroupId }
                    .ifEmpty { audioTracks }
                    .distinctBy { it.label }
                matchingAudio.forEach { audio ->
                    val title = "${audio.label} - ${variant.label}"
                    if (seen.add(title)) {
                        val pairUrl = streamInterceptor.registerPair(
                            key = "$title-${variant.url.hashCode()}",
                            audioLabel = audio.label,
                            audioUrl = audio.url,
                            videoUrl = variant.url,
                            resolution = variant.res,
                            bandwidth = variant.bandwidth,
                        )
                        videos.add(
                            Video(
                                videoUrl = pairUrl,
                                videoTitle = title,
                                headers = streamHeaders,
                                subtitleTracks = subtitleTracks,
                            ),
                        )
                    }
                }
            }
        } else {
            uniqueVariants.forEach { variant ->
                val title = variant.label
                val dedupeKey = "$title|${variant.url}"
                if (seen.add(dedupeKey)) {
                    videos.add(
                        Video(
                            videoUrl = variant.url,
                            videoTitle = title,
                            headers = streamHeaders,
                            subtitleTracks = subtitleTracks,
                        ),
                    )
                }
            }
        }

        return videos
    }

    private fun normalizeAudioLabel(raw: String): String = when {
        raw.equals("jpn", ignoreCase = true) || raw.equals("ja", ignoreCase = true) || raw.contains("japanese", ignoreCase = true) -> "Japanese"
        raw.equals("eng", ignoreCase = true) || raw.equals("en", ignoreCase = true) || raw.contains("english", ignoreCase = true) -> "English"
        raw.equals("hin", ignoreCase = true) || raw.equals("hi", ignoreCase = true) || raw.contains("hindi", ignoreCase = true) -> "Hindi"
        else -> raw.replaceFirstChar { it.uppercase() }
    }

    private fun standardQuality(height: Int, rawRes: String?): String = when {
        height >= 2000 -> "2160p"
        height >= 1400 -> "1440p"
        height >= 1000 -> "1080p"
        height >= 700 -> "720p"
        height >= 450 -> "480p"
        height >= 340 -> "360p"
        height >= 200 -> "240p"
        height > 0 -> "${height}p"
        !rawRes.isNullOrBlank() -> rawRes
        else -> "Auto"
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val preferredQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        val preferredAudio = preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT) ?: PREF_AUDIO_DEFAULT

        fun audioRank(title: String): Int {
            val lang = title.substringBefore(" - ")
            if (preferredAudio != "auto" && lang.equals(preferredAudio, ignoreCase = true)) return -1
            return when {
                lang.equals("Japanese", ignoreCase = true) -> 0
                lang.equals("English", ignoreCase = true) -> 1
                lang.equals("Hindi", ignoreCase = true) -> 2
                else -> 3
            }
        }

        fun qualityValue(title: String): Int = Regex("""(\d{3,4})p""").find(title)?.groupValues?.get(1)?.toIntOrNull() ?: 0

        return sortedWith(
            compareBy<Video> { audioRank(it.videoTitle) }
                .thenBy { it.videoTitle.substringBefore(" - ") }
                .thenByDescending { it.videoTitle.contains(preferredQuality, ignoreCase = true) }
                .thenByDescending { qualityValue(it.videoTitle) },
        )
    }

    // ============================== Preferences ===========================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_AUDIO_KEY,
            title = "Preferred audio",
            entries = listOf("Japanese", "English", "Auto"),
            entryValues = listOf("Japanese", "English", "auto"),
            default = PREF_AUDIO_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            entries = listOf("1080p", "720p", "480p", "Auto"),
            entryValues = listOf("1080", "720", "480", "Auto"),
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_LATEST_AUDIO_KEY,
            title = "Latest updates audio filter",
            entries = listOf("All", "Sub", "Dub"),
            entryValues = listOf("all", "sub", "dub"),
            default = PREF_LATEST_AUDIO_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_PREFETCH_KEY,
            title = "Segment prefetch",
            entries = listOf("Off", "10%", "20%", "30%", "40%", "50%", "60%", "70%", "80%", "90%", "100%"),
            entryValues = listOf("0", "10", "20", "30", "40", "50", "60", "70", "80", "90", "100"),
            default = PREF_PREFETCH_DEFAULT,
            summary = "Prefetch upcoming stream tokens ahead of playback (%s)",
        )
        screen.addSwitchPreference(
            key = PREF_FETCH_DESCRIPTION_KEY,
            title = "Fetch anime description",
            summary = "Use EpisodeMetadataFetcher (AniList/Kitsu/Jikan/TMDB) for anime synopsis and metadata.",
            default = PREF_FETCH_DESCRIPTION_DEFAULT,
        )
        screen.addSwitchPreference(
            key = PREF_FETCH_EPISODE_SUMMARIES_KEY,
            title = "Fetch episode summaries",
            summary = "Use EpisodeMetadataFetcher for episode summaries while keeping website episode thumbnails.",
            default = PREF_FETCH_EPISODE_SUMMARIES_DEFAULT,
        )
    }

    // ============================== Helpers ===============================

    private fun extractIdFromPath(path: String): String {
        val parts = path.trim().trimStart('/').split('/')
        return parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: parts.last()
    }

    private fun parseStatus(status: String?): Int = when {
        status == null -> SAnime.UNKNOWN
        status.contains("airing", ignoreCase = true) -> SAnime.ONGOING
        status.contains("finished", ignoreCase = true) || status.contains("completed", ignoreCase = true) -> SAnime.COMPLETED
        else -> SAnime.UNKNOWN
    }

    companion object {
        private val VIDEO_ID_REGEX = Regex("""/api/anime/video/([^/]+)/stream/""")
        private val ATTR_URI_REGEX = Regex("""URI="([^"]+)"""")
        private val ATTR_GROUP_ID_REGEX = Regex("""GROUP-ID="([^"]+)"""")
        private val ATTR_NAME_REGEX = Regex("""NAME="([^"]+)"""")
        private val ATTR_LANG_REGEX = Regex("""LANGUAGE="([^"]+)"""")
        private val ATTR_RES_REGEX = Regex("""RESOLUTION=(\d+x\d+)""")
        private val ATTR_BW_REGEX = Regex("""BANDWIDTH=(\d+)""")
        private val ATTR_AUDIO_REGEX = Regex("""AUDIO="([^"]+)"""")

        private const val PAGE_SIZE = 20
        private const val EPISODES_PER_PAGE = 50
        private const val MAX_EPISODE_PAGES = 40

        private const val PREF_AUDIO_KEY = "pref_audio"
        private const val PREF_AUDIO_DEFAULT = "Japanese"

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"

        private const val PREF_PREFETCH_KEY = "pref_prefetch_pct"
        private const val PREF_PREFETCH_DEFAULT = "10"

        private const val PREF_LATEST_AUDIO_KEY = "pref_latest_audio"
        private const val PREF_LATEST_AUDIO_DEFAULT = "all"

        private const val PREF_FETCH_DESCRIPTION_KEY = "pref_fetch_description"
        private const val PREF_FETCH_DESCRIPTION_DEFAULT = true

        private const val PREF_FETCH_EPISODE_SUMMARIES_KEY = "pref_fetch_episode_summaries"
        private const val PREF_FETCH_EPISODE_SUMMARIES_DEFAULT = true
    }
}
