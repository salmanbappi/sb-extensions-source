package eu.kanade.tachiyomi.animeextension.en.anv

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.parseHlsMasterPlaylist
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.getPreferencesLazy
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import uy.kohesive.injekt.injectLazy

@Source
abstract class Anv :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val json: Json by injectLazy()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val preferences: SharedPreferences by getPreferencesLazy()

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Referer", "$baseUrl/")
        .set("Origin", baseUrl)

    override fun getFilterList(): AnimeFilterList = AnvFilters.getFilterList()

    private suspend fun catalogRequest(operation: String, variables: CatalogVariables): CatalogResponse {
        val variablesJson = json.encodeToString(variables)
        val getUrl = "$baseUrl/api/catalog".toHttpUrl().newBuilder()
            .addQueryParameter("operation", operation)
            .addQueryParameter("variables", variablesJson)
            .build()
            .toString()

        val reqHeadersBuilder = headersBuilder()
            .set("Accept", "application/json")
            .set("Sec-Fetch-Site", "same-origin")
            .set("Sec-Fetch-Mode", "cors")
            .set("Sec-Fetch-Dest", "empty")

        val request = if (getUrl.length <= MAX_GET_URL_LENGTH) {
            GET(getUrl, reqHeadersBuilder.build())
        } else {
            val body = json.encodeToString(CatalogRequest(operation, variables))
                .toRequestBody(jsonMediaType)
            POST(
                "$baseUrl/api/catalog",
                reqHeadersBuilder.set("Content-Type", "application/json").build(),
                body,
            )
        }

        val responseBody = client.newCall(request).awaitSuccess().use { it.body.string() }
        return json.decodeFromString(responseBody)
    }

    private fun AnvMedia.toSAnime(): SAnime = SAnime.create().apply {
        url = slug
        title = this@toSAnime.title?.preferred().orEmpty()
        thumbnail_url = coverImage?.extraLarge ?: coverImage?.large
    }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val res = catalogRequest(
            operation = "PopularAnime",
            variables = CatalogVariables(page = page, perPage = PER_PAGE),
        )
        val list = res.data?.Page?.media.orEmpty().map { it.toSAnime() }
        return AnimesPage(list, list.size >= PER_PAGE)
    }

    // ============================== Latest ================================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val reqHeaders = headersBuilder()
            .set("Accept", "application/json")
            .set("Sec-Fetch-Site", "same-origin")
            .set("Sec-Fetch-Mode", "cors")
            .set("Sec-Fetch-Dest", "empty")
            .build()
        val responseBody = client.newCall(GET("$baseUrl/api/recent-episodes", reqHeaders))
            .awaitSuccess()
            .use { it.body.string() }
        val res = json.decodeFromString<RecentEpisodesResponse>(responseBody)
        val seen = HashSet<String>()
        val list = res.schedules.mapNotNull { it.media }
            .filter { it.slug.isNotBlank() && seen.add(it.slug) }
            .map { it.toSAnime() }
        return AnimesPage(list, false)
    }

    // ============================== Search ================================
    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val trimmed = query.trim()
        val fv = AnvFilters.extract(filters)
        val res = catalogRequest(
            operation = "BrowseAnime",
            variables = CatalogVariables(
                page = page,
                perPage = PER_PAGE,
                search = trimmed.ifEmpty { null },
                sort = listOf(fv.sort ?: "POPULARITY_DESC"),
                genre = fv.genre,
                season = fv.season,
                seasonYear = fv.year,
                format = fv.format,
                status = fv.status,
            ),
        )
        val list = res.data?.Page?.media.orEmpty().map { it.toSAnime() }
        return AnimesPage(list, list.size >= PER_PAGE)
    }

    // ===================== Anime Details & Episodes =======================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val slug = anime.url.substringAfterLast("/").substringBefore("?")
        val res = catalogRequest(
            operation = "AnimeDetail",
            variables = CatalogVariables(slug = slug),
        )
        val media = res.data?.Media ?: return SAnimeUpdate(anime, episodes)

        val updatedAnime = if (fetchDetails) {
            SAnime.create().apply {
                url = media.slug
                title = media.title?.preferred().orEmpty()
                thumbnail_url = media.coverImage?.extraLarge ?: media.coverImage?.large
                description = media.description?.let { Jsoup.parse(it).text().trim() }
                genre = media.genres.joinToString(", ").ifBlank { null }
                author = media.studios?.nodes?.joinToString(", ") { it.name }?.ifBlank { null }
                status = when (media.status?.uppercase()) {
                    "RELEASING" -> SAnime.ONGOING
                    "FINISHED" -> SAnime.COMPLETED
                    "CANCELLED" -> SAnime.CANCELLED
                    "HIATUS" -> SAnime.ON_HIATUS
                    else -> SAnime.UNKNOWN
                }
            }
        } else {
            anime
        }

        val updatedEpisodes = if (fetchEpisodes) {
            val streamEps = media.streamingEpisodes
            val count = maxOf(streamEps.size, media.episodes ?: 0)
            (1..count).map { epNum ->
                val info = streamEps.getOrNull(epNum - 1)
                SEpisode.create().apply {
                    episode_number = epNum.toFloat()
                    name = info?.title?.takeIf { it.isNotBlank() } ?: "Episode $epNum"
                    url = "${media.slug}|${media.id}|${media.idMal ?: ""}|$epNum"
                }
            }.reversed()
        } else {
            episodes
        }

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    // ========================= Hosters & Videos ===========================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val parts = episode.url.split("|")
        if (parts.size < 4) return emptyList()
        val slug = parts[0]
        val anilistId = parts[1].toLongOrNull() ?: return emptyList()
        val malId = parts[2].toLongOrNull()
        val epNum = parts[3].toIntOrNull() ?: return emptyList()

        val epPageUrl = "$baseUrl/anime/$slug-episode-$epNum"
        // Visit episode page and collect shiro_watch from Set-Cookie OR cookieJar
        // so both /api/episode and ExoPlayer HLS requests send it reliably.
        val pageResp = client.newCall(GET(epPageUrl, headers)).awaitSuccess()
        val setCookies = pageResp.headers.values("Set-Cookie")
            .map { it.substringBefore(";").trim() }
            .filter { it.isNotEmpty() }
        pageResp.close()

        val jarCookies = client.cookieJar.loadForRequest(epPageUrl.toHttpUrl())
            .map { "${it.name}=${it.value}" }
        val cookieHeader = (setCookies + jarCookies)
            .distinctBy { it.substringBefore("=") }
            .joinToString("; ")

        val epHeaders = headersBuilder()
            .set("Accept", "*/*")
            .set("Content-Type", "application/json")
            .set("Origin", baseUrl)
            .set("Referer", epPageUrl)
            .set("Sec-Fetch-Dest", "empty")
            .set("Sec-Fetch-Mode", "cors")
            .set("Sec-Fetch-Site", "same-origin")
            .apply {
                if (cookieHeader.isNotEmpty()) set("Cookie", cookieHeader)
            }
            .build()

        val body = json.encodeToString(EpisodeApiRequest(anilistId, malId, epNum))
            .toRequestBody(jsonMediaType)

        val responseBody = client.newCall(POST("$baseUrl/api/episode", epHeaders, body))
            .awaitSuccess()
            .use { it.body.string() }
        val apiRes = json.decodeFromString<EpisodeApiResponse>(responseBody)
        if (apiRes.status != "ready") {
            throw Exception("anv.to episode unavailable (status=${apiRes.status})")
        }

        val videoHeaders = headersBuilder()
            .set("Referer", epPageUrl)
            .set("Origin", baseUrl)
            .apply {
                if (cookieHeader.isNotEmpty()) set("Cookie", cookieHeader)
            }
            .build()

        // Group all languages together under ONE Hoster folder per server name.
        // Inside each Hoster, videoTitle shows language + quality (no server name).
        val prefAudioLang = preferences.getString(PREF_AUDIO_LANG_KEY, PREF_AUDIO_LANG_DEFAULT) ?: PREF_AUDIO_LANG_DEFAULT
        val prefServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT
        val prefQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        val excludedServers = preferences.getStringSet(PREF_EXCLUDE_SERVERS_KEY, emptySet()).orEmpty()
        val enabledAudio = (
            preferences.getStringSet(PREF_ENABLED_AUDIO_LANGS_KEY, PREF_ENABLED_AUDIO_LANGS_DEFAULT)
                ?: PREF_ENABLED_AUDIO_LANGS_DEFAULT
            )
            .map { it.lowercase() }
            .toSet()

        val serverVideos = LinkedHashMap<String, MutableList<Video>>()
        val serverUrls = LinkedHashMap<String, String>()
        val errors = mutableListOf<String>()

        apiRes.variants.forEach { variant ->
            val variantLabel = when (variant.id.lowercase()) {
                "sub" -> "Japanese"
                "dub" -> "English"
                else -> variant.label.ifBlank { variant.id.replaceFirstChar { it.uppercase() } }
            }
            variant.sources.forEach { source ->
                if (source.url.isBlank()) return@forEach
                val serverName = source.label.ifBlank { "Server" }
                if (serverName in excludedServers) return@forEach
                val streamUrl = if (source.url.startsWith("http")) source.url else "$baseUrl${source.url}"
                val tracks = source.tracks.mapNotNull { track ->
                    if (track.src.isBlank()) return@mapNotNull null
                    val subUrl = if (track.src.startsWith("http")) track.src else "$baseUrl${track.src}"
                    Track(subUrl, track.label.ifBlank { track.language.ifBlank { "Subtitle" } })
                }

                val extracted = extractHlsVideos(
                    streamUrl = streamUrl,
                    variantLabel = variantLabel,
                    videoHeaders = videoHeaders,
                    tracks = tracks,
                    onError = { err -> errors.add("$variantLabel/$serverName: $err") },
                )
                if (extracted.isEmpty()) return@forEach
                serverUrls.putIfAbsent(serverName, streamUrl)
                serverVideos.getOrPut(serverName) { mutableListOf() }.addAll(extracted)
            }
        }

        if (serverVideos.isEmpty()) {
            val detail = errors.joinToString("; ").ifBlank { "no sources returned" }
            throw Exception("anv.to failed ($detail)")
        }

        return serverVideos.entries
            .sortedBy { (serverName, _) -> if (serverName.equals(prefServer, ignoreCase = true)) 0 else 1 }
            .map { (serverName, videos) ->
                val uniqueVideos = videos.distinctBy { it.videoTitle.lowercase() }
                val filteredVideos = if (enabledAudio.isEmpty()) {
                    uniqueVideos
                } else {
                    uniqueVideos
                        .filter { video -> video.videoTitle.substringBefore(" - ").lowercase() in enabledAudio }
                        .ifEmpty { uniqueVideos }
                }
                val sortedVideos = filteredVideos.sortedWith(
                    compareBy<Video>(
                        { if (it.videoTitle.startsWith(prefAudioLang, ignoreCase = true)) 0 else 1 },
                        { if (it.videoTitle.contains(prefQuality)) 0 else 1 },
                    ).thenByDescending { QUALITY_NUMBER_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 }
                        .thenBy { it.videoTitle.lowercase() },
                )
                Hoster(
                    hosterUrl = serverUrls[serverName].orEmpty(),
                    hosterName = serverName,
                    videoList = sortedVideos,
                    lazy = false,
                )
            }
    }

    private fun extractHlsVideos(
        streamUrl: String,
        variantLabel: String,
        videoHeaders: Headers,
        tracks: List<Track>,
        onError: (String) -> Unit,
    ): List<Video> {
        return try {
            val resp = client.newCall(GET(streamUrl, videoHeaders)).execute()
            if (!resp.isSuccessful) {
                val code = resp.code
                resp.close()
                onError("HTTP $code")
                return emptyList()
            }
            val body = resp.use { it.body.string() }
            if (!body.contains("#EXTM3U")) {
                onError("invalid m3u8")
                return emptyList()
            }

            val variants = parseHlsMasterPlaylist(streamUrl, body)
                ?: return listOf(
                    Video(
                        videoUrl = streamUrl,
                        videoTitle = variantLabel,
                        headers = videoHeaders,
                        subtitleTracks = tracks,
                    ),
                )

            val videos = variants.flatMap { variant ->
                val res = variant.attributes["RESOLUTION"]
                val quality = res?.substringAfter('x', missingDelimiterValue = "")
                    ?.takeIf { it.isNotBlank() }
                    ?.let { "${it}p" }
                    ?: "Auto"
                if (variant.audioTracks.isNotEmpty()) {
                    variant.audioTracks
                        .distinctBy { it.lang.lowercase() }
                        .map { audioTrack ->
                            Video(
                                videoUrl = variant.url,
                                videoTitle = "${audioTrack.lang} - $quality",
                                headers = videoHeaders,
                                subtitleTracks = tracks + variant.subtitleTracks,
                                audioTracks = listOf(audioTrack),
                            )
                        }
                } else {
                    listOf(
                        Video(
                            videoUrl = variant.url,
                            videoTitle = "$variantLabel - $quality",
                            headers = videoHeaders,
                            subtitleTracks = tracks + variant.subtitleTracks,
                        ),
                    )
                }
            }

            videos
        } catch (e: Exception) {
            onError(e.message ?: e.javaClass.simpleName)
            emptyList()
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = hoster.videoList ?: emptyList()

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_AUDIO_LANG_KEY,
            title = "Preferred audio",
            default = PREF_AUDIO_LANG_DEFAULT,
            summary = "%s",
            entries = AUDIO_LANGUAGES,
            entryValues = AUDIO_LANGUAGES,
        )

        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred server",
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
            entries = SERVERS,
            entryValues = SERVERS,
        )

        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
            entries = listOf("1080p", "720p", "480p", "360p"),
            entryValues = listOf("1080", "720", "480", "360"),
        )

        screen.addSetPreference(
            key = PREF_EXCLUDE_SERVERS_KEY,
            title = "Hide servers",
            summary = "Servers left out of the server list",
            entries = SERVERS,
            entryValues = SERVERS,
            default = emptySet(),
        )

        screen.addSetPreference(
            key = PREF_ENABLED_AUDIO_LANGS_KEY,
            title = "Audio languages",
            summary = "Audio languages shown in the server list",
            entries = AUDIO_LANGUAGES,
            entryValues = AUDIO_LANGUAGES,
            default = PREF_ENABLED_AUDIO_LANGS_DEFAULT,
        )
    }

    companion object {
        private const val PER_PAGE = 24
        private const val MAX_GET_URL_LENGTH = 2048
        private val QUALITY_NUMBER_REGEX = Regex("""(\d+)p""")

        private const val PREF_AUDIO_LANG_KEY = "pref_audio_language"
        private const val PREF_AUDIO_LANG_DEFAULT = "Japanese"

        private val AUDIO_LANGUAGES = listOf(
            "Japanese",
            "English",
            "French",
            "German",
            "Hindi",
            "Italian",
            "Polish",
            "Portuguese",
            "Spanish",
            "Tamil",
            "Telugu",
            "Thai",
        )

        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "Orange"

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080"

        private const val PREF_EXCLUDE_SERVERS_KEY = "pref_exclude_servers"
        private const val PREF_ENABLED_AUDIO_LANGS_KEY = "pref_enabled_audio_langs"
        private val PREF_ENABLED_AUDIO_LANGS_DEFAULT = setOf("Japanese", "English")

        private val SERVERS = listOf("Orange", "Banana", "Pear")
    }
}
