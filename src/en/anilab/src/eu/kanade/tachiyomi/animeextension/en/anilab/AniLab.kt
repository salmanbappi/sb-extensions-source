package eu.kanade.tachiyomi.animeextension.en.anilab

import android.util.LruCache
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
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMapBlocking
import keiyoushi.utils.parallelMapNotNullBlocking
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import uy.kohesive.injekt.injectLazy
import java.net.URLEncoder

@Serializable
data class HomeResponseDto(
    val featured: PostDetailsDto? = null,
    val sections: List<SectionDto>? = null,
)

@Serializable
data class SectionDto(
    val name: String? = null,
    val posts: List<PostDto>? = null,
)

@Serializable
data class PostsResponseDto(
    val posts: List<PostDto>? = null,
)

@Serializable
data class PostDto(
    val id: Long? = null,
    val poster: String? = null,
    val age: String? = null,
)

@Serializable
data class SeasonDto(
    val id: Long? = null,
    val poster: String? = null,
    val title: String? = null,
)

@Serializable
data class PostDetailsDto(
    val id: Long? = null,
    val type: String? = null,
    val title: String? = null,
    val poster: String? = null,
    val overview: String? = null,
    val status: String? = null,
    val runtime: String? = null,
    val premiered: String? = null,
    val rating: String? = null,
    val age: String? = null,
    val score: Float? = null,
    val genres: String? = null,
    val seasons: List<SeasonDto>? = null,
    val related: List<PostDto>? = null,
    val similar: List<PostDto>? = null,
)

@Serializable
data class EpisodesResponseDto(
    val list: List<EpisodeItemDto>? = null,
)

@Serializable
data class EpisodeItemDto(
    val id: String? = null,
    val name: String? = null,
    val number: String? = null,
    val filler: Boolean = false,
    val servers: List<ServerItemDto>? = null,
)

@Serializable
data class ServersResponseDto(
    val list: List<ServerItemDto>? = null,
)

@Serializable
data class ServerItemDto(
    val id: String? = null,
    val name: String? = null,
    val lang: String? = null,
)

@Serializable
data class KyotoStreamDto(
    val link: String? = null,
    val subtitles: List<KyotoSubtitleDto>? = null,
)

@Serializable
data class KyotoSubtitleDto(
    val file: String? = null,
    val label: String? = null,
    val lang: String? = null,
    val default: Boolean = false,
) {
    // The "OFF" entry is the player's "subtitles off" option, not a track
    fun toTrack(): Track? = file?.takeIf { lang != "OFF" }?.let { Track(it, label ?: lang.orEmpty()) }
}

@Source
abstract class AniLab :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    override fun headersBuilder() = super.headersBuilder()
        .set("User-Agent", "okhttp/4.12.0")
        .set("Accept", "application/json")

    private val deviceModel by lazy { KyotoInterceptor.getDeviceModel(preferences) }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = addInterceptor(KyotoInterceptor { deviceModel })

    private val playlistUtils by lazy {
        PlaylistUtils(client, headers)
    }

    private val metadataFetcher by lazy {
        EpisodeMetadataFetcher(client, json)
    }

    private val serverCache by lazy { LruCache<String, List<ServerItemDto>>(SERVER_CACHE_SIZE) }

    // ============================== Popular ===============================

    private fun buildPopularRequest(page: Int): Request = if (page == 1) {
        GET("$baseUrl/home", headers)
    } else {
        GET("$baseUrl/category?id=1&page=$page", headers)
    }

    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(buildPopularRequest(page)).execute().use { parsePopularResponse(it) }
    }

    private fun parsePopularResponse(response: Response): AnimesPage {
        val requestUrl = response.request.url.toString()
        val posts = if (requestUrl.endsWith("/home")) {
            val homeData = response.parseAs<HomeResponseDto>()
            val items = mutableListOf<PostDto>()
            homeData.sections?.forEach { section ->
                section.posts?.let { items.addAll(it) }
            }
            items.distinctBy { it.id }
        } else {
            val data = response.parseAs<PostsResponseDto>()
            data.posts ?: emptyList()
        }

        return parsePosts(posts, hasNextPage = posts.isNotEmpty())
    }

    // ============================== Latest ================================

    private fun buildLatestRequest(page: Int): Request = GET("$baseUrl/latest?page=$page", headers)

    override suspend fun getLatestUpdates(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(buildLatestRequest(page)).execute().use { parseLatestResponse(it) }
    }

    private fun parseLatestResponse(response: Response): AnimesPage {
        val data = response.parseAs<PostsResponseDto>()
        val posts = data.posts ?: emptyList()
        return parsePosts(posts, hasNextPage = posts.isNotEmpty())
    }

    // =============================== Search ===============================

    private fun buildSearchRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val categoryFilter = filters.filterIsInstance<Filters.CategoryFilter>().firstOrNull()
        return when {
            query.isNotBlank() -> {
                val encodedQuery = URLEncoder.encode(query.trim(), "UTF-8")
                GET("$baseUrl/search?query=$encodedQuery&page=$page", headers)
            }

            categoryFilter != null && !categoryFilter.isDefault() -> {
                GET("$baseUrl/category?id=${categoryFilter.toUriPart()}&page=$page", headers)
            }

            else -> {
                GET("$baseUrl/latest?page=$page", headers)
            }
        }
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(buildSearchRequest(page, query, filters)).execute().use { response ->
            val posts = response.parseAs<PostsResponseDto>().posts ?: emptyList()
            parsePosts(posts, hasNextPage = posts.isNotEmpty())
        }
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        Filters.CategoryFilter(),
    )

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

        val detailsDeferred = if (fetchDetails) {
            async {
                val details = client.newCall(buildDetailsRequest(anime)).execute().use { parseDetailsResponse(it) }
                enrichDetails(details)
            }
        } else {
            null
        }

        val episodesDeferred = if (fetchEpisodes) {
            async { loadEpisodes(anime) }
        } else {
            null
        }

        SAnimeUpdate(
            anime = detailsDeferred?.await() ?: anime,
            episodes = episodesDeferred?.await() ?: episodes,
        )
    }

    private suspend fun enrichDetails(details: SAnime): SAnime {
        val loadDescriptions = preferences.getBoolean(PREF_LOAD_DESCRIPTIONS_KEY, PREF_LOAD_DESCRIPTIONS_DEFAULT)
        if (loadDescriptions) {
            runCatching {
                val meta = metadataFetcher.fetchAnimeMetadata(details.title)
                if (meta != null) {
                    val existingDesc = details.description ?: ""
                    val separator = "\n\n---\n\n"
                    val structuredBlock = if (existingDesc.contains(separator)) {
                        existingDesc.substringAfter(separator)
                    } else {
                        null
                    }

                    val altTitlesBlock = if (meta.altTitles.isNotEmpty()) {
                        EpisodeMetadataFetcher.formatAlternativeTitles(details.title, *meta.altTitles.toTypedArray())
                    } else {
                        null
                    }

                    val linksBlock = EpisodeMetadataFetcher.formatDatabaseLinks(
                        malId = meta.malId,
                        anilistId = meta.anilistId,
                        imdbId = meta.imdbId,
                        tmdbId = meta.tmdbId,
                        tvdbId = meta.tvdbId,
                        anidbId = meta.anidbId,
                        isMovie = details.author?.contains("movie", ignoreCase = true) == true,
                    )

                    val synopsis = meta.synopsis?.takeIf { it.isNotBlank() }
                        ?: existingDesc.substringBefore(separator).takeIf { it.isNotBlank() }

                    details.description = EpisodeMetadataFetcher.buildStructuredDescription(
                        synopsis = synopsis,
                        bannerUrl = meta.bannerUrl,
                        altTitlesBlock = altTitlesBlock,
                        detailsBlock = structuredBlock,
                        linksBlock = linksBlock,
                    )
                }
            }
        }
        return details
    }

    private fun buildDetailsRequest(anime: SAnime): Request = GET("$baseUrl/post?id=${anime.url.toPostId()}", headers)

    private fun parseDetailsResponse(response: Response): SAnime {
        val data = response.parseAs<PostDetailsDto>()
        val isMovie = data.type?.contains("movie", ignoreCase = true) == true
        val seasonsCount = data.seasons?.size?.let { if (it > 0) it + 1 else null }
        val detailsBlock = EpisodeMetadataFetcher.formatMediaDetails(
            isMovie = isMovie,
            runtime = data.runtime,
            premiered = data.premiered,
            status = data.status,
            contentRating = data.age ?: data.rating,
            seasonsCount = seasonsCount,
        )
        return SAnime.create().apply {
            title = data.title ?: ""
            thumbnail_url = data.poster
            description = EpisodeMetadataFetcher.buildStructuredDescription(
                synopsis = data.overview,
                detailsBlock = detailsBlock,
            )
            genre = data.genres
            status = when {
                data.status?.contains("airing", ignoreCase = true) == true -> SAnime.ONGOING
                data.status?.contains("finished", ignoreCase = true) == true -> SAnime.COMPLETED
                else -> SAnime.UNKNOWN
            }
            author = data.type
            initialized = true
        }
    }

    // =========================== Related Anime ============================

    override val hasRelatedAnime = true

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> = withContext(Dispatchers.IO) {
        val animes = client.newCall(buildDetailsRequest(anime)).execute().use { parseRelatedAnime(it) }
        if (animes.isEmpty()) emptyList() else listOf(Related("Related", animes))
    }

    private fun parseRelatedAnime(response: Response): List<SAnime> {
        val data = response.parseAs<PostDetailsDto>()
        val seen = mutableSetOf<Long>()
        data.id?.let { seen.add(it) }

        val relatedPosts = buildList {
            data.seasons?.forEach { season ->
                val id = season.id ?: return@forEach
                if (seen.add(id)) add(PostDto(id = id, poster = season.poster))
            }
            data.related?.forEach { post ->
                val id = post.id ?: return@forEach
                if (seen.add(id)) add(post)
            }
            data.similar?.forEach { post ->
                val id = post.id ?: return@forEach
                if (seen.add(id)) add(post)
            }
        }

        return parsePosts(relatedPosts, hasNextPage = false).animes
    }

    // ============================== Episodes ==============================

    private suspend fun loadEpisodes(anime: SAnime): List<SEpisode> {
        val episodes = client.newCall(buildEpisodeListRequest(anime)).execute().use { parseEpisodeListResponse(it) }
        return enrichEpisodes(anime, episodes)
    }

    private suspend fun enrichEpisodes(anime: SAnime, episodes: List<SEpisode>): List<SEpisode> {
        val loadThumbnails = preferences.getBoolean(PREF_LOAD_THUMBNAILS_KEY, PREF_LOAD_THUMBNAILS_DEFAULT)
        val loadTitles = preferences.getBoolean(PREF_LOAD_TITLES_KEY, PREF_LOAD_TITLES_DEFAULT)
        val loadDescriptions = preferences.getBoolean(PREF_LOAD_DESCRIPTIONS_KEY, PREF_LOAD_DESCRIPTIONS_DEFAULT)

        if (!loadThumbnails && !loadTitles && !loadDescriptions) return episodes

        val resolvedTitle = if (anime.title.isNotBlank() && !anime.title.startsWith("Anime #")) {
            anime.title
        } else {
            runCatching {
                val detailResponse = client.newCall(GET("$baseUrl/post?id=${anime.url.toPostId()}", headers)).execute()
                val detail = detailResponse.parseAs<PostDetailsDto>()
                detail.title ?: anime.title
            }.getOrDefault(anime.title)
        }

        return runCatching {
            val metadataMap = metadataFetcher.fetch(
                malId = "",
                animeTitle = resolvedTitle,
                fallbackThumbnailUrl = anime.thumbnail_url,
            )
            if (metadataMap.isEmpty()) return episodes

            episodes.map { episode ->
                val num = episode.episode_number.toInt()
                val altNum = Regex("""#(\d+)""").find(episode.name)?.groupValues?.get(1)?.toIntOrNull()
                val meta = metadataMap[num] ?: (altNum?.let { metadataMap[it] }) ?: return@map episode

                episode.apply {
                    if (loadThumbnails && !meta.thumbnailUrl.isNullOrEmpty() && (preview_url.isNullOrEmpty() || preview_url!!.contains("SiteTitle"))) {
                        preview_url = meta.thumbnailUrl
                    }
                    if (loadDescriptions && !meta.description.isNullOrEmpty()) {
                        summary = meta.description
                    }
                    if (loadTitles && !meta.title.isNullOrBlank()) {
                        val isFiller = name.endsWith(" (Filler)")
                        val baseName = if (isFiller) name.removeSuffix(" (Filler)").trim() else name
                        name = if (isFiller) {
                            "$baseName - ${meta.title} (Filler)"
                        } else {
                            "$baseName - ${meta.title}"
                        }
                    }
                }
            }
        }.getOrDefault(episodes)
    }

    private fun buildEpisodeListRequest(anime: SAnime): Request {
        val postId = anime.url.toPostId().toString()
        val body = FormBody.Builder()
            .add("id", postId)
            .add("token", "undefined")
            .build()
        return Request.Builder().url("${KyotoInterceptor.PLAY_URL}/episodes").post(body).build()
    }

    private fun parseEpisodeListResponse(response: Response): List<SEpisode> {
        val postId = (response.request.body as? FormBody)?.let { form ->
            (0 until form.size).firstOrNull { form.name(it) == "id" }?.let { form.value(it) }
        }.orEmpty()
        val data = response.parseAs<EpisodesResponseDto>()
        val episodes = data.list ?: emptyList()

        val minEpNumber = episodes.minOfOrNull { it.number?.toFloatOrNull() ?: 1f } ?: 1f
        val offset = if (minEpNumber > 1f) minEpNumber - 1f else 0f

        val numberingMode = preferences.getString(PREF_EP_RENUMBER_KEY, PREF_EP_RENUMBER_DEFAULT) ?: PREF_EP_RENUMBER_DEFAULT

        return episodes.mapNotNull { ep ->
            val epId = ep.id ?: return@mapNotNull null
            val rawNum = ep.number?.toFloatOrNull() ?: 1f
            val adjustedNum = if (offset > 0f) rawNum - offset else rawNum

            val epNumber = when (numberingMode) {
                "absolute" -> rawNum
                else -> adjustedNum
            }

            val baseName = when (numberingMode) {
                "season" -> "Episode ${adjustedNum.toInt()}"

                "absolute" -> ep.name ?: "Episode ${rawNum.toInt()}"

                else -> { // "both"
                    if (offset > 0f) {
                        "Episode ${adjustedNum.toInt()} (#${rawNum.toInt()})"
                    } else {
                        ep.name ?: "Episode ${rawNum.toInt()}"
                    }
                }
            }

            val epUrl = "$postId/$epId"
            ep.servers?.let {
                serverCache.put(epUrl, it)
                serverCache.put("$postId#$epId", it)
            }

            SEpisode.create().apply {
                name = if (ep.filler) "$baseName (Filler)" else baseName
                episode_number = epNumber
                url = epUrl
                fillermark = ep.filler
            }
        }.reversed()
    }

    // ============================== Hosters (2-Tier Folders) ==============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val (postId, epId) = parseEpisodeUrl(episode.url)
        val servers = serverCache[episode.url]
            ?: serverCache["$postId#$epId"]
            ?: fetchServers(postId, epId)

        // Group servers by Server # (e.g. Server #1, Server #2) to keep SUB and DUB in the same folder
        val serverMap = linkedMapOf<String, MutableList<Pair<String, String>>>()

        servers.forEach { server ->
            val sId = server.id ?: return@forEach
            val rawName = server.name ?: ""
            val serverNumMatch = Regex("""Server\s*#?(\d+)""", RegexOption.IGNORE_CASE).find(rawName)
            val serverNum = serverNumMatch?.groupValues?.get(1) ?: "1"
            val langType = if (rawName.contains("dub", ignoreCase = true) || server.lang?.equals("dub", ignoreCase = true) == true) "DUB" else "SUB"

            serverMap.getOrPut(serverNum) { mutableListOf() }.add(langType to sId)
        }

        if (serverMap.isEmpty()) {
            return servers.distinctBy { it.id }.mapNotNull { server ->
                val sId = server.id ?: return@mapNotNull null
                val langType = if (server.name?.contains("dub", ignoreCase = true) == true || server.lang?.equals("dub", ignoreCase = true) == true) "DUB" else "SUB"
                Hoster(
                    hosterName = server.name ?: "Server",
                    hosterUrl = "$postId|$langType:$sId",
                )
            }
        }

        val prefServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT

        return serverMap.map { (serverNum, entries) ->
            val folderName = "Server #$serverNum"
            val encodedTarget = "$postId|" + entries.distinctBy { it.second }.joinToString(";") { "${it.first}:${it.second}" }
            Hoster(
                hosterName = folderName,
                hosterUrl = encodedTarget,
            )
        }.sortedWith(
            compareByDescending<Hoster> { it.hosterName.contains(prefServer, ignoreCase = true) }
                .thenBy { if (it.hosterName.contains("Server #1")) 1 else 2 },
        )
    }

    private suspend fun fetchServers(postId: String, epId: String): List<ServerItemDto> {
        if (postId.isBlank() || epId.isBlank()) return emptyList()
        return runCatching {
            val body = FormBody.Builder().add("id", postId).add("episode", epId).build()
            val req = Request.Builder().url("${KyotoInterceptor.PLAY_URL}/servers").post(body).build()
            client.newCall(req).awaitSuccess().parseAs<ServersResponseDto>().list.orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun parseEpisodeUrl(url: String): Pair<String, String> {
        val rawPost = when {
            url.contains('/') -> url.substringBefore('/')
            url.contains('#') -> url.substringBefore('#')
            else -> ""
        }
        val epId = when {
            url.contains('/') -> url.substringAfter('/')
            url.contains('#') -> url.substringAfter('#')
            else -> url
        }
        val normalizedPostId = if (rawPost.isNotBlank()) rawPost.toPostId().toString() else ""
        return normalizedPostId to epId
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val raw = hoster.hosterUrl
        val postId: String
        val targets: List<Pair<String, String>> // (lang, serverId)

        if (raw.contains('|')) {
            val parts = raw.split('|', limit = 2)
            postId = parts[0]
            val rest = parts[1]
            targets = rest.split(";").mapNotNull { entry ->
                val p = entry.split(":", limit = 2)
                if (p.size == 2) {
                    p[0] to p[1]
                } else if (entry.isNotBlank()) {
                    "SUB" to entry
                } else {
                    null
                }
            }
        } else if (raw.contains('/')) {
            postId = raw.substringBefore('/')
            val serverId = raw.substringAfter('/')
            targets = listOf("SUB" to serverId)
        } else {
            return emptyList()
        }

        if (targets.isEmpty() || postId.isBlank()) return emptyList()

        return targets.parallelCatchingFlatMapBlocking { (lang, serverId) ->
            val body = FormBody.Builder().add("id", postId).add("server", serverId).build()
            val req = Request.Builder().url("${KyotoInterceptor.PLAY_URL}/stream").post(body).build()
            val streamJson = runCatching {
                client.newCall(req).awaitSuccess().parseAs<KyotoStreamDto>()
            }.getOrNull() ?: return@parallelCatchingFlatMapBlocking emptyList()

            val m3u8Url = streamJson.link?.takeIf { it.isNotBlank() } ?: return@parallelCatchingFlatMapBlocking emptyList()
            val subTracks = streamJson.subtitles.orEmpty().mapNotNull { it.toTrack() }

            playlistUtils.extractFromHls(
                playlistUrl = m3u8Url,
                videoNameGen = { quality -> "$lang - $quality" },
                subtitleList = subTracks,
            )
        }.sortVideos()
    }

    // ============================== Settings ==============================

    override fun List<Video>.sortVideos(): List<Video> {
        val prefQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        val prefLang = preferences.getString(PREF_LANG_KEY, PREF_LANG_DEFAULT) ?: PREF_LANG_DEFAULT

        return this.sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(prefQuality) }
                .thenByDescending { it.videoTitle.startsWith(prefLang, ignoreCase = true) }
                .thenByDescending { getResolution(it.videoTitle) },
        )
    }

    private fun getResolution(title: String): Int {
        val match = Regex("""(\d+)p""").find(title)
        return match?.groupValues?.get(1)?.toIntOrNull() ?: 0
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = PREF_QUALITY_TITLE,
            entries = PREF_QUALITY_ENTRIES,
            entryValues = PREF_QUALITY_ENTRIES,
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_LANG_KEY,
            title = PREF_LANG_TITLE,
            entries = PREF_LANG_ENTRIES,
            entryValues = PREF_LANG_VALUES,
            default = PREF_LANG_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = PREF_SERVER_TITLE,
            entries = PREF_SERVER_ENTRIES,
            entryValues = PREF_SERVER_VALUES,
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_EP_RENUMBER_KEY,
            title = PREF_EP_RENUMBER_TITLE,
            entries = PREF_EP_RENUMBER_ENTRIES,
            entryValues = PREF_EP_RENUMBER_VALUES,
            default = PREF_EP_RENUMBER_DEFAULT,
            summary = "%s",
        )
        screen.addSwitchPreference(
            key = PREF_LOAD_THUMBNAILS_KEY,
            title = PREF_LOAD_THUMBNAILS_TITLE,
            summary = PREF_LOAD_THUMBNAILS_SUMMARY,
            default = PREF_LOAD_THUMBNAILS_DEFAULT,
        )
        screen.addSwitchPreference(
            key = PREF_LOAD_TITLES_KEY,
            title = PREF_LOAD_TITLES_TITLE,
            summary = PREF_LOAD_TITLES_SUMMARY,
            default = PREF_LOAD_TITLES_DEFAULT,
        )
        screen.addSwitchPreference(
            key = PREF_LOAD_DESCRIPTIONS_KEY,
            title = PREF_LOAD_DESCRIPTIONS_TITLE,
            summary = PREF_LOAD_DESCRIPTIONS_SUMMARY,
            default = PREF_LOAD_DESCRIPTIONS_DEFAULT,
        )
    }

    // ============================= Utilities ==============================

    private fun parsePosts(posts: List<PostDto>, hasNextPage: Boolean): AnimesPage {
        val animeList = posts.parallelMapNotNullBlocking { post ->
            val id = post.id ?: return@parallelMapNotNullBlocking null
            runCatching {
                val detail = client.newCall(GET("$baseUrl/post?id=$id", headers)).execute().use {
                    it.parseAs<PostDetailsDto>()
                }
                SAnime.create().apply {
                    title = detail.title ?: "Anime #$id"
                    thumbnail_url = detail.poster ?: post.poster
                    url = id.toString()
                }
            }.getOrElse {
                SAnime.create().apply {
                    title = "Anime #$id"
                    thumbnail_url = post.poster
                    url = id.toString()
                }
            }
        }
        return AnimesPage(animeList, hasNextPage)
    }

    companion object {
        private const val POST_ID_OFFSET = 1_000_000_000L
        private val POST_ID_REGEX = Regex("""\d+$""")

        private fun String.toPostId(): Long {
            val id = POST_ID_REGEX.find(trimEnd('/'))?.value?.toLongOrNull() ?: 0L
            return if (id in 1 until POST_ID_OFFSET) id + POST_ID_OFFSET else id
        }

        private const val SERVER_CACHE_SIZE = 2000

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val PREF_QUALITY_ENTRIES = listOf("1080p", "720p", "360p")

        private const val PREF_LANG_KEY = "preferred_lang"
        private const val PREF_LANG_TITLE = "Preferred audio language"
        private const val PREF_LANG_DEFAULT = "SUB"
        private val PREF_LANG_ENTRIES = listOf("SUB", "DUB")
        private val PREF_LANG_VALUES = listOf("SUB", "DUB")

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_TITLE = "Preferred server"
        private const val PREF_SERVER_DEFAULT = "Server #1"
        private val PREF_SERVER_ENTRIES = listOf("Server #1", "Server #2")
        private val PREF_SERVER_VALUES = listOf("Server #1", "Server #2")

        private const val PREF_EP_RENUMBER_KEY = "ep_renumber_mode"
        private const val PREF_EP_RENUMBER_TITLE = "Episode numbering for sequels"
        private const val PREF_EP_RENUMBER_DEFAULT = "both"
        private val PREF_EP_RENUMBER_ENTRIES = listOf(
            "Season numbering with absolute (Episode 1 (#73))",
            "Season numbering only (Episode 1)",
            "Absolute numbering (Episode 73)",
        )
        private val PREF_EP_RENUMBER_VALUES = listOf("both", "season", "absolute")

        private const val PREF_LOAD_THUMBNAILS_KEY = "pref_load_thumbnails"
        private const val PREF_LOAD_THUMBNAILS_TITLE = "Enrich episode thumbnails"
        private const val PREF_LOAD_THUMBNAILS_SUMMARY = "Fetch per-episode preview stills from AniList/TMDB/Kitsu"
        private const val PREF_LOAD_THUMBNAILS_DEFAULT = true

        private const val PREF_LOAD_TITLES_KEY = "pref_load_titles"
        private const val PREF_LOAD_TITLES_TITLE = "Enrich episode titles"
        private const val PREF_LOAD_TITLES_SUMMARY = "Fetch episode titles from AniList/TMDB/Kitsu"
        private const val PREF_LOAD_TITLES_DEFAULT = true

        private const val PREF_LOAD_DESCRIPTIONS_KEY = "pref_load_descriptions"
        private const val PREF_LOAD_DESCRIPTIONS_TITLE = "Enrich descriptions & summaries"
        private const val PREF_LOAD_DESCRIPTIONS_SUMMARY = "Fetch canonical synopses & descriptions from AniList/TMDB/Kitsu"
        private const val PREF_LOAD_DESCRIPTIONS_DEFAULT = true
    }
}
