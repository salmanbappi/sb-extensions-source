package eu.kanade.tachiyomi.animeextension.en.anilight

import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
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
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.interceptor.rateLimit
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.model.VideoThumbnails
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import uy.kohesive.injekt.injectLazy
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Anilight :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    private val playlistUtils by lazy { PlaylistUtils(network.client, headers) }

    private val streamProxy by lazy { AniLightStreamProxy(network.client) }

    private val megaPlayExtractor by lazy { MegaPlayExtractor(network.client, playlistUtils, streamProxy) }

    private val watchCache = ConcurrentHashMap<String, CachedWatch>()

    @Volatile
    private var cachedSession: SourceSession? = null

    private val sessionLock = Any()

    // The upstream API allows 100 req/min and answers 429 beyond that.
    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 6, period = 1.seconds)

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        val url = "$API_BASE/filter".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("sort", "POPULARITY_DESC")
            .build()
            .toString()

        val dto = client.newCall(GET(url, headers)).execute().use { it.parseAs<FilterResponseDto>(json) }
        val animes = (dto.media ?: emptyList()).map { it.toSAnime(getTitleLangPref()) }
        AnimesPage(animes, dto.pageInfo?.hasNextPage ?: false)
    }

    // ============================== Latest ================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        if (page == 1) {
            val dto = client.newCall(GET("$API_BASE/homepage", headers)).execute().use {
                it.parseAs<HomepageResponseDto>(json)
            }
            val recentList = dto.recentlyAddedEpisodes
            if (!recentList.isNullOrEmpty()) {
                return@withContext AnimesPage(recentList.map { it.toSAnime(getTitleLangPref()) }, true)
            }
        }

        val url = "$API_BASE/filter".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("sort", "TRENDING_DESC")
            .build()
            .toString()

        val dto = client.newCall(GET(url, headers)).execute().use { it.parseAs<FilterResponseDto>(json) }
        val animes = (dto.media ?: emptyList()).map { it.toSAnime(getTitleLangPref()) }
        AnimesPage(animes, dto.pageInfo?.hasNextPage ?: false)
    }

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        val urlBuilder = "$API_BASE/filter".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())

        if (query.isNotBlank()) {
            urlBuilder.addQueryParameter("search", query.trim())
        }

        var sortApplied = false
        for (filter in filters) {
            when (filter) {
                is Filters.SortFilter -> {
                    val sort = filter.toUriPart()
                    if (sort.isNotBlank()) {
                        urlBuilder.addQueryParameter("sort", sort)
                        sortApplied = true
                    }
                }

                is Filters.FormatFilter -> {
                    val format = filter.toUriPart()
                    if (format.isNotBlank()) {
                        urlBuilder.addQueryParameter("format", format)
                    }
                }

                is Filters.StatusFilter -> {
                    val status = filter.toUriPart()
                    if (status.isNotBlank()) {
                        urlBuilder.addQueryParameter("status", status)
                    }
                }

                is Filters.SeasonFilter -> {
                    val season = filter.toUriPart()
                    if (season.isNotBlank()) {
                        urlBuilder.addQueryParameter("season", season)
                    }
                }

                is Filters.YearFilter -> {
                    val year = filter.state.trim()
                    if (year.isNotBlank() && year.toIntOrNull() != null) {
                        urlBuilder.addQueryParameter("seasonYear", year)
                    }
                }

                is Filters.GenreFilter -> {
                    val included = filter.getIncluded()
                    if (included.isNotEmpty()) {
                        urlBuilder.addQueryParameter("genres", included.joinToString(","))
                    }
                }

                else -> {}
            }
        }

        if (!sortApplied && query.isBlank()) {
            urlBuilder.addQueryParameter("sort", "POPULARITY_DESC")
        }

        val dto = client.newCall(GET(urlBuilder.build().toString(), headers)).execute().use {
            it.parseAs<FilterResponseDto>(json)
        }
        val animes = (dto.media ?: emptyList()).map { it.toSAnime(getTitleLangPref()) }
        AnimesPage(animes, dto.pageInfo?.hasNextPage ?: false)
    }

    override fun getFilterList(): AnimeFilterList = Filters.getFilterList()

    // =========================== Anime Details & Episodes ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = withContext(Dispatchers.IO) {
        val slug = anime.url.substringBefore("#").trim('/')
        val detailsDeferred = if (fetchDetails) {
            async {
                val item = client.newCall(GET("$API_BASE/anime/$slug", headers)).execute().use {
                    it.parseAs<MediaItemDto>(json)
                }
                anime.apply {
                    val titlePref = getTitleLangPref()
                    title = item.getTitle(titlePref)
                    thumbnail_url = item.coverImage?.extraLarge ?: item.coverImage?.large
                    description = buildString {
                        item.description?.let {
                            append(it.replace(Regex("<[^>]*>"), "").trim())
                            append("\n\n")
                        }
                        item.season?.let { s ->
                            append("Season: ${s.lowercase().replaceFirstChar { it.uppercase() }}")
                            item.seasonYear?.let { y -> append(" $y") }
                            append("\n")
                        }
                        item.format?.let { append("Format: $it\n") }
                        item.episodes?.let { append("Episodes: $it\n") }
                        item.averageScore?.let { append("Score: $it%\n") }
                        item.studios?.nodes?.mapNotNull { it.name }?.distinct()?.takeIf { it.isNotEmpty() }?.let {
                            append("Studios: ${it.joinToString()}\n")
                        }
                    }.trim()
                    genre = item.genres?.joinToString()
                    status = when (item.status?.uppercase()) {
                        "RELEASING", "ONGOING" -> SAnime.ONGOING
                        "FINISHED", "COMPLETED" -> SAnime.COMPLETED
                        "CANCELLED" -> SAnime.CANCELLED
                        "HIATUS", "ON_HIATUS" -> SAnime.ON_HIATUS
                        else -> SAnime.UNKNOWN
                    }
                    initialized = true
                }
            }
        } else {
            null
        }

        val episodesDeferred = if (fetchEpisodes) {
            async<List<SEpisode>> {
                val dto = fetchWatchDto(slug, forceRefresh = true) ?: return@async emptyList()
                val animeId = dto.id ?: return@async emptyList()

                (dto.episodes ?: emptyList()).map { ep ->
                    val epNum = ep.number ?: 1f
                    val epNumInt = if (epNum % 1f == 0f) epNum.toInt().toString() else epNum.toString()
                    val epTitle = ep.title?.trim()
                    val hasSub = ep.sub == true || ep.embed_url?.sub != null
                    val hasDub = ep.dub == true || ep.embed_url?.dub != null

                    SEpisode.create().apply {
                        name = when {
                            epTitle.isNullOrBlank() || epTitle.equals("Episode $epNumInt", true) -> "Episode $epNumInt"
                            else -> "Episode $epNumInt: $epTitle"
                        }
                        episode_number = epNum
                        url = "$slug#id=$animeId&ep=$epNumInt"
                        scanlator = when {
                            hasSub && hasDub -> "Sub & Dub"
                            hasDub -> "Dub"
                            else -> "Sub"
                        }
                        fillermark = ep.isFiller == true
                    }
                }.reversed()
            }
        } else {
            null
        }

        SAnimeUpdate(
            anime = detailsDeferred?.await() ?: anime,
            episodes = episodesDeferred?.await() ?: episodes,
        )
    }

    // ============================ Hoster List =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> = withContext(Dispatchers.IO) {
        val slug = episode.url.substringBefore("#").trim('/')
        if (slug.isBlank()) return@withContext emptyList()

        val fragment = episode.url.substringAfter("#", "")
        val params = fragment.split("&").associate {
            val parts = it.split("=", limit = 2)
            parts[0] to (parts.getOrNull(1) ?: "")
        }

        val epNum = params["ep"]?.takeIf { it.isNotBlank() }
            ?: if (episode.episode_number % 1f == 0f) episode.episode_number.toInt().toString() else "${episode.episode_number}"

        val dto = try {
            fetchWatchDto(slug)
        } catch (_: Exception) {
            return@withContext emptyList()
        } ?: return@withContext emptyList()

        val animeId = params["id"]?.takeIf { it.isNotBlank() } ?: dto.id?.toString().orEmpty()
        val episodeDto = (dto.episodes ?: emptyList()).firstOrNull { it.matchesEp(epNum) }
        val embedSub = episodeDto?.embed_url?.sub.orEmpty()
        val embedDub = episodeDto?.embed_url?.dub.orEmpty()

        val apiLangs = buildList {
            if (episodeDto == null || episodeDto.sub == true || embedSub.isNotBlank()) add("sub")
            if (episodeDto?.dub == true || embedDub.isNotBlank()) add("dub")
            if (isEmpty()) add("sub")
        }

        val embedLangs = buildList {
            if (embedSub.isNotBlank()) add("sub")
            if (embedDub.isNotBlank()) add("dub")
        }

        val prefServer = (preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT)
            .takeIf { it in PROVIDER_VALUES } ?: PREF_SERVER_DEFAULT
        val excludedServers = preferences.getStringSet(PREF_EXCLUDE_KEY, emptySet())?.toSet().orEmpty()

        val hosters = buildList {
            if (DEFAULT_PROVIDER !in excludedServers && animeId.isNotBlank()) {
                add(
                    Hoster(
                        hosterName = "Default · MP4 (${langsLabel(apiLangs)})",
                        hosterUrl = "$animeId|$epNum|$DEFAULT_PROVIDER|${apiLangs.joinToString(",")}|$embedSub|$embedDub|$slug",
                    ),
                )
            }
            if (BACKUP_PROVIDER !in excludedServers && animeId.isNotBlank()) {
                add(
                    Hoster(
                        hosterName = "Backup · HLS (${langsLabel(apiLangs)})",
                        hosterUrl = "$animeId|$epNum|$BACKUP_PROVIDER|${apiLangs.joinToString(",")}|$embedSub|$embedDub|$slug",
                    ),
                )
            }
            if (MEG_PROVIDER !in excludedServers && embedLangs.isNotEmpty()) {
                add(
                    Hoster(
                        hosterName = "MegaPlay · HLS (${langsLabel(embedLangs)})",
                        hosterUrl = "$animeId|$epNum|$MEG_PROVIDER|${embedLangs.joinToString(",")}|$embedSub|$embedDub|$slug",
                    ),
                )
            }
        }

        hosters.sortedByDescending { it.providerId() == prefServer }
    }

    private fun fetchWatchDto(slug: String, forceRefresh: Boolean = false): WatchResponseDto? {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            watchCache[slug]?.takeIf { now - it.cachedAt < WATCH_CACHE_TTL_MS }?.let { return it.dto }
        }
        val dto = client.newCall(GET("$API_BASE/watch/$slug", headers)).execute().use {
            it.parseAs<WatchResponseDto>(json)
        }
        watchCache[slug] = CachedWatch(dto, now)
        return dto
    }

    private fun Hoster.providerId(): String = hosterUrl.split("|").getOrNull(2).orEmpty()

    private fun EpisodeDto.episodeKey(): String = (number ?: 1f).let {
        if (it % 1f == 0f) it.toInt().toString() else it.toString()
    }

    private fun EpisodeDto.matchesEp(target: String): Boolean {
        val key = episodeKey()
        if (key.equals(target, ignoreCase = true)) return true
        val keyF = key.toFloatOrNull() ?: return false
        val targetF = target.toFloatOrNull() ?: return false
        return keyF == targetF
    }

    private fun langsLabel(langs: List<String>): String = langs.distinct().joinToString(", ") {
        if (it.equals("dub", ignoreCase = true)) "Dub" else "Sub"
    }

    // ============================ Seek Previews ===========================

    override suspend fun fetchVideoThumbnails(video: Video): VideoThumbnails? {
        val internal = video.internalData
        if (!internal.startsWith(MegaPlayExtractor.THUMBNAILS_PREFIX)) return null
        val vttUrl = internal.removePrefix(MegaPlayExtractor.THUMBNAILS_PREFIX).toHttpUrlOrNull() ?: return null
        val vttHeaders = headersBuilder().set("Referer", "${MegaPlayExtractor.MEGAPLAY}/").build()
        return network.client.get(vttUrl, vttHeaders).use { resp ->
            VideoThumbnails.fromVtt(resp)
        }
    }

    // ============================ Video Links =============================

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val parts = hoster.hosterUrl.split("|")
        if (parts.size < 4) return emptyList()

        val animeId = parts[0]
        val epNum = parts[1]
        val providerId = parts[2]
        val langs = parts[3].split(",").filter { it.isNotBlank() }.distinct()
        val embedSub = parts.getOrNull(4).orEmpty()
        val embedDub = parts.getOrNull(5).orEmpty()

        // MegaPlay embeds are separate from `/api/sources`.
        if (providerId == MEG_PROVIDER) {
            return langs.parallelCatchingFlatMap { rawLang ->
                val isDub = rawLang.equals("dub", ignoreCase = true)
                val embedUrl = if (isDub) embedDub else embedSub
                if (embedUrl.isBlank()) return@parallelCatchingFlatMap emptyList<Video>()
                megaPlayExtractor.videosFromEmbed(embedUrl, isDub)
            }.sortVideos()
        }

        val isBackup = providerId == BACKUP_PROVIDER
        val videos = langs.parallelCatchingFlatMap { rawLang ->
            val language = if (rawLang.equals("dub", ignoreCase = true)) "dub" else "sub"
            fetchApiSourcesVideos(
                animeId = animeId,
                epNum = epNum,
                language = language,
                backup = isBackup,
            )
        }

        if (videos.isNotEmpty()) {
            return videos.sortVideos()
        }

        // Fallback to MegaPlay when the API returned nothing for this episode.
        if (embedSub.isNotBlank() || embedDub.isNotBlank()) {
            val fallbackLangs = buildList {
                if (embedSub.isNotBlank()) add("sub")
                if (embedDub.isNotBlank()) add("dub")
            }
            val megaFallback = fallbackLangs.parallelCatchingFlatMap { rawLang ->
                val isDub = rawLang.equals("dub", ignoreCase = true)
                val embedUrl = if (isDub) embedDub else embedSub
                if (embedUrl.isBlank()) return@parallelCatchingFlatMap emptyList<Video>()
                megaPlayExtractor.videosFromEmbed(embedUrl, isDub)
            }
            if (megaFallback.isNotEmpty()) return megaFallback.sortVideos()
        }

        return emptyList()
    }

    private fun fetchApiSourcesVideos(
        animeId: String,
        epNum: String,
        language: String,
        backup: Boolean,
    ): List<Video> {
        val dto = fetchSourcesDto(animeId, epNum, language, backup, allowRetry = true) ?: return emptyList()
        val isDub = language.equals("dub", ignoreCase = true)

        val subtitleTracks = dto.tracks.orEmpty().mapNotNull { track ->
            val kind = track.kind.orEmpty()
            if (kind.isNotBlank() && !kind.equals("captions", true) && !kind.equals("subtitles", true)) {
                return@mapNotNull null
            }
            val rawUrl = track.url?.takeIf { it.isNotBlank() } ?: track.file?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val resolvedUrl = resolveCaptionUrl(rawUrl)
            Track(url = resolvedUrl, lang = track.label ?: track.lang ?: "English")
        }

        val audioBadge = when {
            isDub -> "[Dub]"
            subtitleTracks.isNotEmpty() -> "[Soft Sub]"
            else -> "[Sub]"
        }
        val vHeaders = streamHeaders()

        return dto.sources.orEmpty().flatMap { src ->
            val rawUrl = src.url?.takeIf { it.isNotBlank() } ?: return@flatMap emptyList()
            val resolvedUrl = resolveSourceUrl(rawUrl)
            val isHls = src.type.equals("hls", true) ||
                src.type.orEmpty().contains("mpegurl", true) ||
                resolvedUrl.contains(".m3u8", true)
            val qualityLabel = src.quality?.takeIf { it.isNotBlank() }?.let {
                if (it.equals("auto", true)) "Auto" else it
            } ?: if (isHls) "Auto" else "Video"

            if (isHls) {
                runCatching {
                    playlistUtils.extractFromHls(
                        playlistUrl = resolvedUrl,
                        masterHeaders = vHeaders,
                        videoHeaders = vHeaders,
                        videoNameGen = { q -> "$q $audioBadge" },
                        subtitleList = subtitleTracks,
                    )
                }.getOrElse {
                    listOf(
                        Video(
                            videoUrl = resolvedUrl,
                            videoTitle = "$qualityLabel $audioBadge",
                            headers = vHeaders,
                            subtitleTracks = subtitleTracks,
                        ),
                    )
                }
            } else {
                listOf(
                    Video(
                        videoUrl = resolvedUrl,
                        videoTitle = "$qualityLabel $audioBadge",
                        headers = vHeaders,
                        subtitleTracks = subtitleTracks,
                    ),
                )
            }
        }
    }

    private fun fetchSourcesDto(
        animeId: String,
        epNum: String,
        language: String,
        backup: Boolean,
        allowRetry: Boolean,
    ): SourcesResponseDto? {
        val token = getSourceSessionToken(forceRefresh = false) ?: return null
        val urlBuilder = "$API_BASE/sources".toHttpUrl().newBuilder()
            .addQueryParameter("id", animeId)
            .addQueryParameter("episode", epNum)
            .addQueryParameter("language", language)
        if (backup) {
            urlBuilder.addQueryParameter("backup", "true")
        }

        val reqHeaders = headers.newBuilder()
            .set("Origin", baseUrl)
            .set("Referer", "$baseUrl/")
            .set("x-source-session", token)
            .build()

        return client.newCall(GET(urlBuilder.build().toString(), reqHeaders)).execute().use { resp ->
            if ((resp.code == 401 || resp.code == 403) && allowRetry) {
                getSourceSessionToken(forceRefresh = true) ?: return@use null
                return@use fetchSourcesDto(animeId, epNum, language, backup, allowRetry = false)
            }
            if (!resp.isSuccessful) return@use null
            resp.parseAs<SourcesResponseDto>(json)
        }
    }

    private fun getSourceSessionToken(forceRefresh: Boolean): String? {
        val now = System.currentTimeMillis()
        if (!forceRefresh) {
            cachedSession?.takeIf { it.expiresAt > now + SESSION_REFRESH_BUFFER_MS }?.let { return it.token }
        }
        synchronized(sessionLock) {
            val currentTime = System.currentTimeMillis()
            if (!forceRefresh) {
                cachedSession?.takeIf { it.expiresAt > currentTime + SESSION_REFRESH_BUFFER_MS }?.let { return it.token }
            }
            val apiHeaders = headers.newBuilder()
                .set("Origin", baseUrl)
                .set("Referer", "$baseUrl/")
                .build()

            val dto = runCatching {
                client.newCall(POST("$API_BASE/sources/session", apiHeaders, "{}".toRequestBody(JSON_MEDIA_TYPE)))
                    .execute()
                    .use { resp ->
                        if (resp.isSuccessful) resp.parseAs<SourceSessionResponseDto>(json) else null
                    }
            }.getOrNull() ?: runCatching {
                client.newCall(
                    POST(
                        "$API_BASE/sources/verify",
                        apiHeaders,
                        """{"token":"direct"}""".toRequestBody(JSON_MEDIA_TYPE),
                    ),
                ).execute().use { resp ->
                    if (resp.isSuccessful) resp.parseAs<SourceSessionResponseDto>(json) else null
                }
            }.getOrNull()

            val token = dto?.sessionToken?.takeIf { it.isNotBlank() } ?: return null
            val expiresAt = dto.expiresAt ?: (currentTime + DEFAULT_SESSION_TTL_MS)
            cachedSession = SourceSession(token, expiresAt)
            return token
        }
    }

    private fun resolveSourceUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
        return "$API_BASE/lb/e/$trimmed"
    }

    private fun resolveCaptionUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
        return "$API_BASE/proxy/captions?token=${enc(trimmed)}"
    }

    private fun streamHeaders(): Headers = headers.newBuilder()
        .set("Referer", "$baseUrl/")
        .set("Origin", baseUrl)
        .build()

    override fun List<Video>.sortVideos(): List<Video> {
        val prefQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        val prefAudio = preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT) ?: PREF_AUDIO_DEFAULT

        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains("[$prefAudio]", ignoreCase = true) }
                .thenByDescending { it.videoTitle.contains(prefQuality, ignoreCase = true) }
                .thenByDescending { it.resolution ?: 0 },
        )
    }

    private fun getTitleLangPref(): String = preferences.getString(PREF_TITLE_LANG_KEY, PREF_TITLE_LANG_DEFAULT) ?: PREF_TITLE_LANG_DEFAULT

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_TITLE_LANG_KEY
            title = "Preferred Title Language"
            entries = arrayOf("English", "Romaji", "Native")
            entryValues = arrayOf("english", "romaji", "native")
            setDefaultValue(PREF_TITLE_LANG_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putString(key, newValue as String).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_AUDIO_KEY
            title = "Preferred Audio"
            entries = arrayOf("Soft Sub", "Sub", "Dub")
            entryValues = arrayOf("Soft Sub", "Sub", "Dub")
            setDefaultValue(PREF_AUDIO_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putString(key, newValue as String).commit()
            }
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred Server"
            entries = PROVIDER_ENTRIES
            entryValues = PROVIDER_VALUES
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putString(key, newValue as String).commit()
            }
        }.also(screen::addPreference)

        MultiSelectListPreference(screen.context).apply {
            key = PREF_EXCLUDE_KEY
            title = "Exclude Servers"
            summary = "Servers to hide from the episode's server list"
            entries = PROVIDER_ENTRIES
            entryValues = PROVIDER_VALUES
            setDefaultValue(emptySet<String>())
        }.also(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred Quality"
            entries = arrayOf("1080p", "720p", "480p", "360p", "Auto")
            entryValues = arrayOf("1080", "720", "480", "360", "Auto")
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
            setOnPreferenceChangeListener { _, newValue ->
                preferences.edit().putString(key, newValue as String).commit()
            }
        }.also(screen::addPreference)
    }

    companion object {
        private const val API_BASE = "https://api.anilight.live/api"

        private const val DEFAULT_PROVIDER = "default"
        private const val BACKUP_PROVIDER = "backup"
        private const val MEG_PROVIDER = "meg"

        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private val PROVIDER_ENTRIES = arrayOf(
            "Default · MP4",
            "Backup · HLS",
            "MegaPlay · HLS",
        )

        private val PROVIDER_VALUES = arrayOf(
            DEFAULT_PROVIDER,
            BACKUP_PROVIDER,
            MEG_PROVIDER,
        )

        /** Short cache TTL for `/watch/{slug}` shared between episode and hoster fetches. */
        private const val WATCH_CACHE_TTL_MS = 5 * 60 * 1000L

        /** Refresh source session token 5 minutes before upstream expiry. */
        private const val SESSION_REFRESH_BUFFER_MS = 5 * 60 * 1000L
        private const val DEFAULT_SESSION_TTL_MS = 24 * 60 * 60 * 1000L

        private const val PREF_TITLE_LANG_KEY = "pref_title_lang"
        private const val PREF_TITLE_LANG_DEFAULT = "english"

        private const val PREF_AUDIO_KEY = "pref_audio"
        private const val PREF_AUDIO_DEFAULT = "Soft Sub"

        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = DEFAULT_PROVIDER

        private const val PREF_EXCLUDE_KEY = "pref_exclude_servers"

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
    }
}

// ==============================================================================
// Null-Safe DTO Data Classes (v16 Compliant)
// ==============================================================================

private data class CachedWatch(
    val dto: WatchResponseDto,
    val cachedAt: Long,
)

private data class SourceSession(
    val token: String,
    val expiresAt: Long,
)

@Serializable
data class SourceSessionResponseDto(
    val sessionToken: String? = null,
    val expiresAt: Long? = null,
)

@Serializable
data class SourceItemDto(
    val url: String? = null,
    val quality: String? = null,
    val type: String? = null,
)

@Serializable
data class SourceTrackDto(
    val url: String? = null,
    val file: String? = null,
    val label: String? = null,
    val lang: String? = null,
    val kind: String? = null,
)

@Serializable
data class SourcesResponseDto(
    val sources: List<SourceItemDto>? = null,
    val tracks: List<SourceTrackDto>? = null,
)

@Serializable
data class MediaTitleDto(
    val romaji: String? = null,
    val english: String? = null,
    val native: String? = null,
)

@Serializable
data class ImageDto(
    val large: String? = null,
    val extraLarge: String? = null,
    val color: String? = null,
)

@Serializable
data class MediaItemDto(
    val id: Long? = null,
    val slug: String? = null,
    val anilistId: Long? = null,
    val idMal: Long? = null,
    val title: MediaTitleDto? = null,
    val coverImage: ImageDto? = null,
    val bannerImage: String? = null,
    val description: String? = null,
    val genres: List<String>? = null,
    val averageScore: Int? = null,
    val popularity: Int? = null,
    val episodes: Int? = null,
    val duration: Int? = null,
    val status: String? = null,
    val source: String? = null,
    val season: String? = null,
    val seasonYear: Int? = null,
    val format: String? = null,
    val studios: StudiosDto? = null,
) {
    fun getTitle(pref: String = "english"): String = when (pref.lowercase()) {
        "romaji" -> title?.romaji?.takeIf { it.isNotBlank() }
        "native" -> title?.native?.takeIf { it.isNotBlank() }
        else -> title?.english?.takeIf { it.isNotBlank() }
    } ?: title?.english?.takeIf { it.isNotBlank() }
        ?: title?.romaji?.takeIf { it.isNotBlank() }
        ?: title?.native?.takeIf { it.isNotBlank() }
        ?: "Untitled"

    fun toSAnime(titlePref: String = "english"): SAnime = SAnime.create().apply {
        title = getTitle(titlePref)
        url = slug ?: id?.toString() ?: ""
        thumbnail_url = coverImage?.extraLarge ?: coverImage?.large
        description = this@MediaItemDto.description?.replace(Regex("<[^>]*>"), "")?.trim()
        genre = genres?.joinToString()
        status = when (this@MediaItemDto.status?.uppercase()) {
            "RELEASING", "ONGOING" -> SAnime.ONGOING
            "FINISHED", "COMPLETED" -> SAnime.COMPLETED
            "CANCELLED" -> SAnime.CANCELLED
            "HIATUS", "ON_HIATUS" -> SAnime.ON_HIATUS
            else -> SAnime.UNKNOWN
        }
        fetch_type = FetchType.Episodes
    }
}

@Serializable
data class PageInfoDto(
    val currentPage: Int? = null,
    val hasNextPage: Boolean? = null,
    val lastPage: Int? = null,
    val perPage: Int? = null,
    val total: Int? = null,
)

@Serializable
data class FilterResponseDto(
    val pageInfo: PageInfoDto? = null,
    val media: List<MediaItemDto>? = null,
)

@Serializable
data class HomepageResponseDto(
    val recentlyAddedEpisodes: List<MediaItemDto>? = null,
)

@Serializable
data class EmbedUrlDto(
    val sub: String? = null,
    val dub: String? = null,
)

@Serializable
data class EpisodeDto(
    val number: Float? = null,
    val title: String? = null,
    val jp_title: String? = null,
    val description: String? = null,
    val img: String? = null,
    val isFiller: Boolean? = null,
    val sub: Boolean? = null,
    val dub: Boolean? = null,
    val embed_url: EmbedUrlDto? = null,
)

@Serializable
data class WatchResponseDto(
    val id: Long? = null,
    val episodes: List<EpisodeDto>? = null,
)

@Serializable
data class StudioNodeDto(
    val id: Long? = null,
    val name: String? = null,
)

@Serializable
data class StudiosDto(
    val nodes: List<StudioNodeDto>? = null,
)
