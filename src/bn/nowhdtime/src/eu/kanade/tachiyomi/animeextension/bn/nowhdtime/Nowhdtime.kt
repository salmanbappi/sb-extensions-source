package eu.kanade.tachiyomi.animeextension.bn.nowhdtime

import android.text.InputType
import androidx.preference.EditTextPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import uy.kohesive.injekt.injectLazy
import java.text.SimpleDateFormat
import java.util.Locale

@Source
abstract class Nowhdtime :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true
    override val hasRelatedAnime = true

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    @Volatile
    private var cachedToken: String? = null

    @Volatile
    private var tokenExpiresAtMs: Long = 0L

    @Volatile
    private var cachedCredentialsKey: String? = null

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Accept", "application/json")
        .add("Referer", "$baseUrl/")

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchCatalog(page = page, sort = "popular")

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchCatalog(page = page, sort = "recent")

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        var type = ""
        var sort = "recent"
        var genre = ""
        var language = ""
        var provider = ""
        var year = ""

        filters.forEach { filter ->
            when (filter) {
                is TypeFilter -> type = filter.toValue()
                is SortFilter -> sort = filter.toValue()
                is GenreFilter -> genre = filter.toValue()
                is LanguageFilter -> language = filter.toValue()
                is ProviderFilter -> provider = filter.toValue()
                is YearFilter -> year = filter.state.trim()
                else -> {}
            }
        }

        return fetchCatalog(
            page = page,
            query = query.trim(),
            type = type,
            sort = sort,
            genre = genre,
            language = language,
            provider = provider,
            year = year,
        )
    }

    private suspend fun fetchCatalog(
        page: Int,
        query: String = "",
        type: String = "",
        sort: String = "recent",
        genre: String = "",
        language: String = "",
        provider: String = "",
        year: String = "",
    ): AnimesPage = withContext(Dispatchers.IO) {
        val urlBuilder = "$baseUrl/api/public/catalog".toHttpUrl().newBuilder()
            .addQueryParameter("page", page.toString())
            .addQueryParameter("per_page", PER_PAGE.toString())
            .addQueryParameter("sort", sort.ifBlank { "recent" })

        if (query.isNotBlank()) urlBuilder.addQueryParameter("q", query)
        if (type.isNotBlank()) urlBuilder.addQueryParameter("type", type)
        if (genre.isNotBlank()) urlBuilder.addQueryParameter("genre", genre)
        if (language.isNotBlank()) urlBuilder.addQueryParameter("language", language)
        if (provider.isNotBlank()) urlBuilder.addQueryParameter("provider", provider)
        if (year.matches(Regex("""^\d{4}$"""))) urlBuilder.addQueryParameter("year", year)

        val response = client.newCall(GET(urlBuilder.build().toString(), headers)).execute()
        val data = response.use {
            if (!it.isSuccessful) {
                throw Exception("NowHDTime catalog failed (HTTP ${it.code})")
            }
            it.body.string().parseAs<CatalogResponse>()
        }

        val items = data.items.filter { it.id > 0 }.map { item ->
            SAnime.create().apply {
                url = "/watch/${item.id}"
                title = item.title
                thumbnail_url = item.posterUrl
            }
        }

        AnimesPage(items, data.page < data.totalPages)
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) {
            return SAnimeUpdate(anime, episodes)
        }

        val contentId = extractContentId(anime.url)
            ?: return SAnimeUpdate(anime, episodes)

        val seo = withContext(Dispatchers.IO) { fetchSeoContent(contentId) }
        val isSeries = seo.mediaType.equals("series", ignoreCase = true) ||
            seo.episodes.isNotEmpty() ||
            (seo.seasonCount ?: 0) > 0

        val updatedAnime = if (fetchDetails) {
            SAnime.create().apply {
                url = "/watch/$contentId"
                title = seo.title.ifBlank { anime.title }
                thumbnail_url = seo.posterUrl ?: anime.thumbnail_url
                genre = seo.genre
                author = seo.productionCompanies
                    .mapNotNull { it.name?.takeIf(String::isNotBlank) }
                    .joinToString(", ")
                    .ifBlank { null }
                status = if (isSeries) SAnime.UNKNOWN else SAnime.COMPLETED

                val scorePosition = preferences.getString(PREF_SCORE_POSITION_KEY, "top") ?: "top"
                val showExtra = preferences.getBoolean(PREF_SHOW_CAST_TRAILER_KEY, true)
                description = buildDescription(seo, scorePosition, showExtra)
            }
        } else {
            anime
        }

        val updatedEpisodes = if (fetchEpisodes) {
            val showThumbnails = preferences.getBoolean(PREF_SHOW_THUMBNAILS_KEY, true)
            if (!isSeries) {
                listOf(
                    SEpisode.create().apply {
                        name = "Play Movie"
                        url = "/watch/$contentId?type=movie&id=$contentId"
                        episode_number = 1F
                        summary = seo.description?.takeIf(String::isNotBlank)
                        preview_url = if (showThumbnails) seo.backdropUrl ?: seo.posterUrl else null
                        date_upload = parseIsoDate(seo.releaseDate)
                    },
                )
            } else if (seo.episodes.isNotEmpty()) {
                seo.episodes.map { ep ->
                    val s = ep.season ?: 1
                    val e = ep.episode ?: 1
                    val epTitle = ep.title?.takeIf(String::isNotBlank) ?: "Episode $e"
                    SEpisode.create().apply {
                        name = "S$s E$e - $epTitle"
                        url = "/watch/$contentId?type=series&id=$contentId&season=$s&episode=$e"
                        episode_number = e.toFloat()
                        summary = ep.overview?.takeIf(String::isNotBlank)
                            ?: ep.description?.takeIf(String::isNotBlank)
                            ?: ep.summary?.takeIf(String::isNotBlank)
                        preview_url = if (showThumbnails) ep.imageUrl else null
                        date_upload = parseIsoDate(ep.airDate)
                    }
                }.reversed()
            } else {
                listOf(
                    SEpisode.create().apply {
                        name = "Watch"
                        url = "/watch/$contentId?type=series&id=$contentId&season=1&episode=1"
                        episode_number = 1F
                        preview_url = if (showThumbnails) seo.backdropUrl ?: seo.posterUrl else null
                        date_upload = parseIsoDate(seo.firstAirDate)
                    },
                )
            }
        } else {
            episodes
        }

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> = withContext(Dispatchers.IO) {
        val contentId = extractContentId(anime.url) ?: return@withContext emptyList()
        val seo = runCatching { fetchSeoContent(contentId) }.getOrNull() ?: return@withContext emptyList()
        if (seo.related.isEmpty()) return@withContext emptyList()

        val items = seo.related.filter { it.id > 0 }.map { rel ->
            SAnime.create().apply {
                url = "/watch/${rel.id}"
                title = rel.title
                thumbnail_url = rel.posterUrl
            }
        }
        if (items.isEmpty()) emptyList() else listOf(Related("Related", items))
    }

    private fun fetchSeoContent(contentId: String): SeoContentDto {
        val response = client.newCall(GET("$baseUrl/api/public/seo/content/$contentId", headers)).execute()
        return response.use {
            if (!it.isSuccessful) {
                throw Exception("NowHDTime details failed (HTTP ${it.code})")
            }
            it.body.string().parseAs<SeoContentDto>()
        }
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val excluded = preferences.getStringSet(PREF_EXCLUDED_SERVERS_KEY, emptySet()) ?: emptySet()
        val hosters = buildList {
            listOf(SERVER_NATIVE, SERVER_STREAMS, SERVER_STREAM).forEach { server ->
                if (server !in excluded) {
                    add(
                        Hoster(
                            hosterName = server,
                            hosterUrl = "$baseUrl${episode.url}&server=$server",
                        ),
                    )
                }
            }
        }
        return hosters.sortHosters()
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val preferredServer = preferences.getString(PREF_SERVER_KEY, SERVER_NATIVE) ?: SERVER_NATIVE
        return sortedByDescending { it.hosterName.equals(preferredServer, ignoreCase = true) }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val url = hoster.hosterUrl.toHttpUrl()
        val contentId = url.queryParameter("id") ?: extractContentId(hoster.hosterUrl)
            ?: throw Exception("Missing NowHDTime content ID")
        val type = url.queryParameter("type") ?: "movie"
        val season = url.queryParameter("season")?.toIntOrNull()
        val episode = url.queryParameter("episode")?.toIntOrNull()
        val server = url.queryParameter("server") ?: hoster.hosterName

        val apiHeaders = buildAuthHeaders(contentId, forceRefresh = false)

        val tracks = mutableListOf<Track>()
        val videos = mutableListOf<Video>()
        val epId = if (type == "series" && season != null && episode != null) {
            resolveEpisodeId(contentId, season, episode, apiHeaders)?.also {
                fetchEpisodeSubtitles(it, apiHeaders, tracks)
            }
        } else {
            null
        }

        var result = fetchServerResult(server, contentId, type, season, episode, epId, apiHeaders)
        if (result is FetchResult.Unauthorized && hasStoredCredentials()) {
            val refreshedHeaders = buildAuthHeaders(contentId, forceRefresh = true)
            result = fetchServerResult(server, contentId, type, season, episode, epId, refreshedHeaders)
        }

        when (result) {
            is FetchResult.Ok -> {
                extractTracksFromJson(result.body, tracks)
                extractVideosFromJson(result.body, contentId, server, tracks, videos)

                // On Native server, only request a backup provider when servers[] didn't already return multiple options
                if (server.equals(SERVER_NATIVE, ignoreCase = true) && videos.size <= 1) {
                    val primaryProvider = extractProviderName(result.body)
                    if (!primaryProvider.isNullOrBlank()) {
                        val backupUrl = buildNativeSourceUrl(contentId, type, season, episode, epId, excludeProvider = primaryProvider)
                        val backupRes = fetchStreamJson(backupUrl, apiHeaders)
                        if (backupRes is FetchResult.Ok) {
                            extractTracksFromJson(backupRes.body, tracks)
                            extractVideosFromJson(backupRes.body, contentId, server, tracks, videos)
                        }
                    }
                }
            }

            FetchResult.Unauthorized -> {
                throw Exception("Sign in to NowHDTime in WebView ($baseUrl/login) to stream.")
            }

            FetchResult.Forbidden -> {
                throw Exception("An active NowHDTime subscription is required to stream.")
            }

            FetchResult.NotFound, FetchResult.Error -> {}
        }

        videos.distinctBy { "${it.videoTitle}|${it.videoUrl.substringBefore('?')}" }
    }

    private fun fetchServerResult(
        server: String,
        contentId: String,
        type: String,
        season: Int?,
        episode: Int?,
        epId: Int?,
        apiHeaders: Headers,
    ): FetchResult = when {
        server.equals(SERVER_NATIVE, ignoreCase = true) -> {
            val nativeUrl = buildNativeSourceUrl(contentId, type, season, episode, epId, excludeProvider = null)
            fetchStreamJson(nativeUrl, apiHeaders)
        }

        server.equals(SERVER_STREAMS, ignoreCase = true) -> {
            val endpoint = if (type == "series") {
                epId?.let { "$baseUrl/api/episodes/$it/streams" }
            } else {
                "$baseUrl/api/content/$contentId/streams"
            }
            if (endpoint != null) fetchStreamJson(endpoint, apiHeaders) else FetchResult.NotFound
        }

        else -> {
            val endpoint = if (type == "series") {
                epId?.let { "$baseUrl/api/episodes/$it/stream" }
            } else {
                "$baseUrl/api/content/$contentId/stream"
            }
            if (endpoint != null) fetchStreamJson(endpoint, apiHeaders) else FetchResult.NotFound
        }
    }

    private fun hasStoredCredentials(): Boolean {
        val username = preferences.getString(PREF_USERNAME_KEY, "")?.trim().orEmpty()
        val password = preferences.getString(PREF_PASSWORD_KEY, "").orEmpty()
        return username.isNotEmpty() && password.isNotEmpty()
    }

    private fun buildAuthHeaders(contentId: String, forceRefresh: Boolean): Headers {
        val builder = headersBuilder()
            .set("Referer", "$baseUrl/user/content/$contentId/watch")
        getAuthToken(forceRefresh)?.let { token ->
            builder.set("Authorization", "Bearer $token")
        }
        return builder.build()
    }

    private fun getAuthToken(forceRefresh: Boolean): String? {
        val username = preferences.getString(PREF_USERNAME_KEY, "")?.trim().orEmpty()
        val password = preferences.getString(PREF_PASSWORD_KEY, "").orEmpty()
        if (username.isEmpty() || password.isEmpty()) {
            cachedToken = null
            cachedCredentialsKey = null
            tokenExpiresAtMs = 0L
            return null
        }

        val credKey = "$username:${password.hashCode()}"
        val now = System.currentTimeMillis()
        if (!forceRefresh && cachedCredentialsKey == credKey && cachedToken != null && now < tokenExpiresAtMs) {
            return cachedToken
        }

        return synchronized(this) {
            val innerNow = System.currentTimeMillis()
            if (!forceRefresh && cachedCredentialsKey == credKey && cachedToken != null && innerNow < tokenExpiresAtMs) {
                return@synchronized cachedToken
            }

            val payload = """{"username":${jsonString(username)},"password":${jsonString(password)},"allow_expired":true}"""
            val request = Request.Builder()
                .url("$baseUrl/api/auth/login")
                .post(payload.toRequestBody("application/json".toMediaType()))
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .header("Referer", "$baseUrl/login")
                .build()

            runCatching {
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    val body = response.body.string().parseAs<LoginResponse>()
                    val token = body.token?.takeIf(String::isNotBlank) ?: return@use null
                    val expiresInSec = (body.expiresIn ?: 3600L).coerceAtLeast(60L)
                    cachedToken = token
                    cachedCredentialsKey = credKey
                    tokenExpiresAtMs = innerNow + (expiresInSec - 30L) * 1000L
                    token
                }
            }.getOrNull()
        }
    }

    private fun jsonString(value: String): String {
        val escaped = buildString(value.length + 2) {
            append('"')
            value.forEach { ch ->
                when (ch) {
                    '"' -> append("\\\"")
                    '\\' -> append("\\\\")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    '\t' -> append("\\t")
                    else -> append(ch)
                }
            }
            append('"')
        }
        return escaped
    }

    private fun buildNativeSourceUrl(
        contentId: String,
        type: String,
        season: Int?,
        episode: Int?,
        episodeId: Int?,
        excludeProvider: String?,
    ): String = "$baseUrl/api/content/$contentId/native-source".toHttpUrl().newBuilder().apply {
        if (type == "series" && episodeId != null) {
            addQueryParameter("episode_id", episodeId.toString())
        } else if (type == "series" && season != null && episode != null) {
            addQueryParameter("season", season.toString())
            addQueryParameter("episode", episode.toString())
        }
        if (!excludeProvider.isNullOrBlank()) {
            addQueryParameter("exclude_provider", excludeProvider)
        }
    }.build().toString()

    private fun extractProviderName(body: String): String? {
        val root = runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        root.findString("provider")?.let { return it }
        return (root["data"] as? JsonObject)?.findString("provider")
    }

    private fun resolveEpisodeId(
        contentId: String,
        seasonNumber: Int,
        episodeNumber: Int,
        apiHeaders: Headers,
    ): Int? {
        val byContent = fetchStreamJson("$baseUrl/api/series/by-content/$contentId", apiHeaders)
        if (byContent !is FetchResult.Ok) return null

        val seriesObj = runCatching { json.parseToJsonElement(byContent.body) as? JsonObject }.getOrNull() ?: return null
        val seriesId = seriesObj.findInt("id", "series_id") ?: return null

        val seasonsRes = fetchStreamJson("$baseUrl/api/series/$seriesId/seasons", apiHeaders)
        if (seasonsRes !is FetchResult.Ok) return null

        val seasons = extractArray(seasonsRes.body, "seasons", "data")
        val targetSeasonId = seasons.firstOrNull { el ->
            val obj = el as? JsonObject ?: return@firstOrNull false
            obj.findInt("season_number", "number", "season") == seasonNumber
        }?.let { (it as? JsonObject)?.findInt("id", "season_id") } ?: return null

        val epsRes = fetchStreamJson("$baseUrl/api/episodes/season/$targetSeasonId", apiHeaders)
        if (epsRes !is FetchResult.Ok) return null

        val episodes = extractArray(epsRes.body, "episodes", "data")
        return episodes.firstOrNull { el ->
            val obj = el as? JsonObject ?: return@firstOrNull false
            obj.findInt("episode_number", "number", "episode") == episodeNumber
        }?.let { (it as? JsonObject)?.findInt("id", "episode_id") }
    }

    private fun fetchEpisodeSubtitles(episodeId: Int, apiHeaders: Headers, out: MutableList<Track>) {
        val res = fetchStreamJson("$baseUrl/api/episodes/$episodeId/subtitles", apiHeaders)
        if (res is FetchResult.Ok) {
            extractTracksFromJson(res.body, out)
        }
    }

    private fun extractTracksFromJson(body: String, out: MutableList<Track>) {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return
        collectTracks(root, out)
    }

    private fun collectTracks(element: JsonElement, out: MutableList<Track>) {
        when (element) {
            is JsonArray -> element.forEach { collectTracks(it, out) }

            is JsonObject -> {
                val url = element.findString("url", "src", "file", "subtitle_url")
                val lang = element.findString("label", "language", "lang", "name") ?: "Subtitle"
                if (url != null && isSubtitleUrl(url)) {
                    if (out.none { it.url == url }) {
                        out.add(Track(url, lang))
                    }
                }
                listOf("subtitles", "tracks", "captions", "data").forEach { key ->
                    element[key]?.let { collectTracks(it, out) }
                }
            }

            else -> {}
        }
    }

    private fun isSubtitleUrl(value: String): Boolean {
        if (!value.startsWith("http://") && !value.startsWith("https://")) return false
        val lower = value.lowercase(Locale.ROOT)
        return ".vtt" in lower || ".srt" in lower || ".ass" in lower || "subtitle" in lower
    }

    private fun extractArray(body: String, vararg keys: String): JsonArray {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return JsonArray(emptyList())
        if (root is JsonArray) return root
        if (root is JsonObject) {
            keys.forEach { key ->
                val child = root[key]
                if (child is JsonArray) return child
                if (child is JsonObject) {
                    keys.forEach { nestedKey ->
                        (child[nestedKey] as? JsonArray)?.let { return it }
                    }
                }
            }
        }
        return JsonArray(emptyList())
    }

    private fun fetchStreamJson(url: String, apiHeaders: Headers): FetchResult = try {
        client.newCall(GET(url, apiHeaders)).execute().use { response ->
            when {
                response.isSuccessful -> FetchResult.Ok(response.body.string())
                response.code == 401 -> FetchResult.Unauthorized
                response.code == 403 -> FetchResult.Forbidden
                response.code == 404 -> FetchResult.NotFound
                else -> FetchResult.Error
            }
        }
    } catch (_: Exception) {
        FetchResult.Error
    }

    private fun extractVideosFromJson(
        body: String,
        contentId: String,
        sourceLabel: String,
        tracks: List<Track>,
        out: MutableList<Video>,
    ) {
        val root = runCatching { json.parseToJsonElement(body) }.getOrNull() ?: return
        val streamHeaders = Headers.Builder()
            .add("Referer", "$baseUrl/user/content/$contentId/watch")
            .add("Origin", baseUrl)
            .build()

        val sortedTracks = sortTracks(tracks)

        collectPlayableUrls(root, sourceLabel, null, streamHeaders, sortedTracks, out)
    }

    private fun sortTracks(tracks: List<Track>): List<Track> {
        val prefLang = preferences.getString(PREF_LANGUAGE_KEY, "en") ?: "en"
        if (prefLang == "original") return tracks
        val langLabel = when (prefLang) {
            "bn" -> "bengali"
            "hi" -> "hindi"
            "ko" -> "korean"
            "ja" -> "japanese"
            else -> "english"
        }
        return tracks.sortedByDescending {
            val l = it.lang.lowercase(Locale.ROOT)
            langLabel in l || l == prefLang
        }
    }

    private fun buildStreamHeaders(obj: JsonObject, defaultHeaders: Headers): Headers {
        val origin = obj.findString("origin")
        val referer = obj.findString("referer")
        val userAgent = obj.findString("user_agent")
        val customHeaders = obj["custom_headers"] as? JsonObject
        if (origin == null && referer == null && userAgent == null && customHeaders == null) {
            return defaultHeaders
        }
        return defaultHeaders.newBuilder().apply {
            if (origin != null) set("Origin", origin)
            if (referer != null) set("Referer", referer)
            if (userAgent != null) set("User-Agent", userAgent)
            customHeaders?.forEach { (k, v) ->
                val valStr = (v as? JsonPrimitive)?.contentOrNull
                if (!valStr.isNullOrBlank()) set(k, valStr)
            }
        }.build()
    }

    private fun collectPlayableUrls(
        element: JsonElement,
        sourceLabel: String,
        qualityHint: String?,
        streamHeaders: Headers,
        tracks: List<Track>,
        out: MutableList<Video>,
    ) {
        when (element) {
            is JsonArray -> element.forEach {
                collectPlayableUrls(it, sourceLabel, qualityHint, streamHeaders, tracks, out)
            }

            is JsonObject -> {
                val objHeaders = buildStreamHeaders(element, streamHeaders)
                val objProvider = element.findString("provider")
                val objQuality = element.findString("quality", "resolution", "label", "name") ?: qualityHint
                val serversArray = element["servers"] as? JsonArray
                val hasServersArray = serversArray != null && serversArray.isNotEmpty()

                if (!hasServersArray) {
                    val urlKeys = listOf("hls_url", "stream_url", "video_url", "url", "src", "file", "manifest_url")
                    urlKeys.forEach { key ->
                        val candidate = (element[key] as? JsonPrimitive)?.contentOrNull ?: return@forEach
                        if (isPlayableUrl(candidate)) {
                            val res = parseResolution(objQuality, candidate)
                            val title = buildString {
                                append(sourceLabel)
                                if (!objProvider.isNullOrBlank()) {
                                    append(" (")
                                    append(objProvider)
                                    append(")")
                                }
                                if (!objQuality.isNullOrBlank()) {
                                    append(" - ")
                                    append(objQuality)
                                } else if (res != null) {
                                    append(" - ${res}p")
                                }
                            }
                            out.add(
                                Video(
                                    videoUrl = candidate,
                                    videoTitle = title,
                                    headers = objHeaders,
                                    resolution = res,
                                    subtitleTracks = tracks,
                                ),
                            )
                        }
                    }
                }

                listOf("data", "stream", "streams", "servers", "sources", "qualities", "playlist", "result").forEach { key ->
                    element[key]?.let { child ->
                        collectPlayableUrls(child, sourceLabel, objQuality, objHeaders, tracks, out)
                    }
                }
            }

            else -> {}
        }
    }

    private fun isPlayableUrl(value: String): Boolean {
        if (!value.startsWith("http://") && !value.startsWith("https://")) return false
        val lower = value.lowercase(Locale.ROOT)
        return ".m3u8" in lower || ".mp4" in lower || ".mkv" in lower || "/hls/" in lower || "/stream" in lower || "manifest" in lower
    }

    private fun parseResolution(quality: String?, url: String): Int? {
        val text = "${quality.orEmpty()} $url"
        return when {
            "2160" in text || "4k" in text.lowercase(Locale.ROOT) -> 2160
            "1080" in text -> 1080
            "720" in text -> 720
            "480" in text -> 480
            "360" in text -> 360
            "240" in text -> 240
            else -> null
        }
    }

    private fun JsonObject.findString(vararg keys: String): String? {
        keys.forEach { key ->
            val v = (this[key] as? JsonPrimitive)?.contentOrNull
            if (!v.isNullOrBlank()) return v
        }
        return null
    }

    private fun JsonObject.findInt(vararg keys: String): Int? {
        keys.forEach { key ->
            val p = this[key] as? JsonPrimitive ?: return@forEach
            p.intOrNull?.let { return it }
            p.contentOrNull?.toIntOrNull()?.let { return it }
        }
        return null
    }

    private fun extractContentId(url: String): String? = watchIdRegex.find(url)?.groupValues?.get(1)
        ?: url.substringAfter("id=").substringBefore("&").takeIf { it.all(Char::isDigit) && it.isNotEmpty() }

    private fun formatScore(score: Double?): String? {
        if (score == null || score <= 0.0) return null
        val stars = buildString {
            val full = (score / 2).toInt().coerceIn(0, 5)
            repeat(full) { append("★") }
            repeat(5 - full) { append("☆") }
        }
        return "$stars ${"%.2f".format(score)}"
    }

    private fun buildDescription(seo: SeoContentDto, position: String, showExtra: Boolean): String {
        val scoreStr = formatScore(seo.rating)
        val metaLines = buildList {
            seo.year?.let { add("Year: $it") }
            seo.duration?.takeIf { it > 0 }?.let { add("Runtime: ${it}m") }
            seo.originalLanguage?.takeIf(String::isNotBlank)?.let { add("Language: ${it.uppercase(Locale.ROOT)}") }
            seo.releaseDate?.takeIf(String::isNotBlank)?.let { add("Released: $it") }
            seo.firstAirDate?.takeIf(String::isNotBlank)?.let { add("First aired: $it") }
            seo.seasonCount?.takeIf { it > 0 }?.let { add("Seasons: $it") }
            seo.episodeCount?.takeIf { it > 0 }?.let { add("Episodes: $it") }
            seo.collection?.name?.takeIf(String::isNotBlank)?.let { add("Collection: $it") }
        }

        val bodyParts = buildList {
            seo.description?.takeIf(String::isNotBlank)?.let(::add)
            if (metaLines.isNotEmpty()) add(metaLines.joinToString(" | "))
            if (showExtra && seo.cast.isNotEmpty()) {
                val castNames = seo.cast.take(6).mapNotNull { member ->
                    val name = member.name?.takeIf(String::isNotBlank) ?: return@mapNotNull null
                    val role = member.character?.takeIf(String::isNotBlank)
                    if (role != null) "$name ($role)" else name
                }
                if (castNames.isNotEmpty()) add("Cast: ${castNames.joinToString(", ")}")
            }
            if (showExtra && !seo.trailerUrl.isNullOrBlank()) {
                add("Trailer: [Watch Trailer](${seo.trailerUrl})")
            }
        }
        val body = bodyParts.joinToString("\n\n")

        if (scoreStr == null) return body
        return when (position) {
            "top" -> if (body.isNotBlank()) "$scoreStr\n\n$body" else scoreStr
            "bottom" -> if (body.isNotBlank()) "$body\n\n$scoreStr" else scoreStr
            else -> body
        }
    }

    private fun parseIsoDate(dateStr: String?): Long {
        if (dateStr.isNullOrBlank()) return 0L
        return runCatching {
            SimpleDateFormat("yyyy-MM-dd", Locale.ENGLISH).parse(dateStr.trim().take(10))?.time ?: 0L
        }.getOrDefault(0L)
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val preferredQuality = preferences.getString(PREF_QUALITY_KEY, "1080p") ?: "1080p"
        val numericQuality = preferredQuality.removeSuffix("p")
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(numericQuality) || it.resolution?.toString() == numericQuality }
                .thenByDescending { it.resolution ?: 0 },
        )
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        EditTextPreference(screen.context).apply {
            key = PREF_USERNAME_KEY
            title = "Account Email / Username"
            summary = "Optional. Leave blank to use WebView (/login) cookies."
            setDefaultValue("")
        }.also(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_PASSWORD_KEY
            title = "Account Password"
            summary = "Optional. Used only for POST /api/auth/login."
            setDefaultValue("")
            setOnBindEditTextListener { editText ->
                editText.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        }.also(screen::addPreference)

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            default = "1080p",
            title = "Preferred Quality",
            summary = "Sort matching resolution to the top.",
            entries = listOf("1080p", "720p", "480p", "360p"),
            entryValues = listOf("1080p", "720p", "480p", "360p"),
        )

        screen.addListPreference(
            key = PREF_SERVER_KEY,
            default = SERVER_NATIVE,
            title = "Preferred Server",
            summary = "Select which NowHDTime server appears first.",
            entries = listOf(SERVER_NATIVE, SERVER_STREAMS, SERVER_STREAM),
            entryValues = listOf(SERVER_NATIVE, SERVER_STREAMS, SERVER_STREAM),
        )

        MultiSelectListPreference(screen.context).apply {
            key = PREF_EXCLUDED_SERVERS_KEY
            title = "Excluded Servers"
            summary = "Hide selected servers from the hoster list."
            entries = arrayOf(SERVER_NATIVE, SERVER_STREAMS, SERVER_STREAM)
            entryValues = arrayOf(SERVER_NATIVE, SERVER_STREAMS, SERVER_STREAM)
            setDefaultValue(emptySet<String>())
        }.also(screen::addPreference)

        screen.addListPreference(
            key = PREF_LANGUAGE_KEY,
            default = "en",
            title = "Preferred Subtitle/Audio Language",
            summary = "Prioritize matching subtitle tracks without hiding others.",
            entries = listOf("English", "Bengali", "Hindi", "Korean", "Japanese", "Original"),
            entryValues = listOf("en", "bn", "hi", "ko", "ja", "original"),
        )

        screen.addListPreference(
            key = PREF_SCORE_POSITION_KEY,
            default = "top",
            title = "Score Display Position",
            summary = "Where to show the rating (e.g. ★★★★☆ 8.29) in the description.",
            entries = listOf("Top of description", "Bottom of description", "Disabled"),
            entryValues = listOf("top", "bottom", "disabled"),
        )

        screen.addSwitchPreference(
            key = PREF_SHOW_THUMBNAILS_KEY,
            default = true,
            title = "Show episode thumbnails",
            summary = "Display thumbnail images in the episode list.",
        )

        screen.addSwitchPreference(
            key = PREF_SHOW_CAST_TRAILER_KEY,
            default = true,
            title = "Show cast & trailer in description",
            summary = "Include top cast members and trailer link in title details.",
        )
    }

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("Note: Sign in via WebView (/login) to stream."),
        TypeFilter(),
        SortFilter(),
        GenreFilter(),
        LanguageFilter(),
        ProviderFilter(),
        YearFilter(),
    )

    private class TypeFilter :
        AnimeFilter.Select<String>(
            "Type",
            arrayOf("All", "Movies", "Series"),
        ) {
        fun toValue(): String = when (state) {
            1 -> "movie"
            2 -> "series"
            else -> ""
        }
    }

    private class SortFilter :
        AnimeFilter.Select<String>(
            "Sort",
            arrayOf("Recent", "Popular", "Rating", "Title"),
        ) {
        fun toValue(): String = when (state) {
            1 -> "popular"
            2 -> "rating"
            3 -> "title"
            else -> "recent"
        }
    }

    private class GenreFilter :
        AnimeFilter.Select<String>(
            "Genre",
            GENRE_PAIRS.map { it.first }.toTypedArray(),
        ) {
        fun toValue(): String = GENRE_PAIRS.getOrNull(state)?.second.orEmpty()
    }

    private class LanguageFilter :
        AnimeFilter.Select<String>(
            "Language",
            LANGUAGE_PAIRS.map { it.first }.toTypedArray(),
        ) {
        fun toValue(): String = LANGUAGE_PAIRS.getOrNull(state)?.second.orEmpty()
    }

    private class ProviderFilter :
        AnimeFilter.Select<String>(
            "Provider",
            PROVIDER_PAIRS.map { it.first }.toTypedArray(),
        ) {
        fun toValue(): String = PROVIDER_PAIRS.getOrNull(state)?.second.orEmpty()
    }

    private class YearFilter : AnimeFilter.Text("Year (e.g. 2026)")

    private sealed class FetchResult {
        data class Ok(val body: String) : FetchResult()
        data object Unauthorized : FetchResult()
        data object Forbidden : FetchResult()
        data object NotFound : FetchResult()
        data object Error : FetchResult()
    }

    @Serializable
    data class LoginResponse(
        val token: String? = null,
        @SerialName("refresh_token") val refreshToken: String? = null,
        @SerialName("expires_in") val expiresIn: Long? = null,
    )

    @Serializable
    data class CatalogResponse(
        val items: List<CatalogItemDto> = emptyList(),
        val page: Int = 1,
        @SerialName("per_page") val perPage: Int = PER_PAGE,
        val total: Int = 0,
        @SerialName("total_pages") val totalPages: Int = 1,
    )

    @Serializable
    data class CatalogItemDto(
        val id: Int = 0,
        val title: String = "",
        val year: Int? = null,
        @SerialName("poster_url") val posterUrl: String? = null,
        @SerialName("backdrop_url") val backdropUrl: String? = null,
        val rating: Double? = null,
        @SerialName("media_type") val mediaType: String? = null,
        val genre: String? = null,
        @SerialName("release_date") val releaseDate: String? = null,
    )

    @Serializable
    data class SeoContentDto(
        val id: Int = 0,
        val title: String = "",
        val description: String? = null,
        val year: Int? = null,
        @SerialName("poster_url") val posterUrl: String? = null,
        @SerialName("backdrop_url") val backdropUrl: String? = null,
        @SerialName("media_type") val mediaType: String? = null,
        val genre: String? = null,
        val rating: Double? = null,
        val duration: Int? = null,
        @SerialName("original_language") val originalLanguage: String? = null,
        @SerialName("release_date") val releaseDate: String? = null,
        @SerialName("first_air_date") val firstAirDate: String? = null,
        @SerialName("production_companies") val productionCompanies: List<CompanyDto> = emptyList(),
        val collection: CollectionDto? = null,
        @SerialName("tmdb_id") val tmdbId: Int? = null,
        @SerialName("trailer_url") val trailerUrl: String? = null,
        @SerialName("season_count") val seasonCount: Int? = null,
        @SerialName("episode_count") val episodeCount: Int? = null,
        val episodes: List<SeoEpisodeDto> = emptyList(),
        val cast: List<CastDto> = emptyList(),
        val related: List<RelatedDto> = emptyList(),
    )

    @Serializable
    data class CompanyDto(
        val name: String? = null,
    )

    @Serializable
    data class CollectionDto(
        val id: Int? = null,
        val name: String? = null,
    )

    @Serializable
    data class CastDto(
        val name: String? = null,
        val character: String? = null,
    )

    @Serializable
    data class SeoEpisodeDto(
        val season: Int? = null,
        val episode: Int? = null,
        val title: String? = null,
        val overview: String? = null,
        val description: String? = null,
        val summary: String? = null,
        @SerialName("air_date") val airDate: String? = null,
        @SerialName("image_url") val imageUrl: String? = null,
    )

    @Serializable
    data class RelatedDto(
        val id: Int = 0,
        val title: String = "",
        @SerialName("poster_url") val posterUrl: String? = null,
        @SerialName("media_type") val mediaType: String? = null,
        val rating: Double? = null,
    )

    companion object {
        private const val PER_PAGE = 24
        private const val SERVER_NATIVE = "Native"
        private const val SERVER_STREAMS = "Streams"
        private const val SERVER_STREAM = "Stream"

        private const val PREF_USERNAME_KEY = "pref_username"
        private const val PREF_PASSWORD_KEY = "pref_password"
        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_EXCLUDED_SERVERS_KEY = "pref_excluded_servers"
        private const val PREF_LANGUAGE_KEY = "pref_language"
        private const val PREF_SCORE_POSITION_KEY = "pref_score_position"
        private const val PREF_SHOW_THUMBNAILS_KEY = "pref_show_thumbnails"
        private const val PREF_SHOW_CAST_TRAILER_KEY = "pref_show_cast_trailer"

        private val watchIdRegex = Regex("""/(?:watch|content)/(\d+)""")

        private val GENRE_PAIRS = listOf(
            "All" to "",
            "Action" to "action",
            "Adventure" to "adventure",
            "Animation" to "animation",
            "Comedy" to "comedy",
            "Crime" to "crime",
            "Documentary" to "documentary",
            "Drama" to "drama",
            "Family" to "family",
            "Fantasy" to "fantasy",
            "Horror" to "horror",
            "Mystery" to "mystery",
            "Romance" to "romance",
            "Science Fiction" to "science-fiction",
            "Thriller" to "thriller",
        )

        private val LANGUAGE_PAIRS = listOf(
            "All" to "",
            "English" to "en",
            "Japanese" to "ja",
            "Korean" to "ko",
            "French" to "fr",
            "Chinese" to "zh",
            "Spanish" to "es",
            "Hindi" to "hi",
            "Telugu" to "te",
            "Tamil" to "ta",
            "Arabic" to "ar",
            "Bengali" to "bn",
            "Urdu" to "ur",
        )

        private val PROVIDER_PAIRS = listOf(
            "All" to "",
            "Netflix" to "Netflix",
            "Amazon Prime Video" to "Amazon Prime Video",
            "Disney Plus" to "Disney Plus",
            "Hulu" to "Hulu",
            "HBO Max" to "HBO Max",
            "Crunchyroll" to "Crunchyroll",
            "Apple TV" to "Apple TV",
            "Zee5" to "Zee5",
            "JioHotstar" to "JioHotstar",
            "Sony Liv" to "Sony Liv",
            "Paramount Plus" to "Paramount Plus",
            "Disney+ Hotstar" to "Disney+ Hotstar",
        )
    }
}
