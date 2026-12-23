package eu.kanade.tachiyomi.animeextension.en.anv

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
import eu.kanade.tachiyomi.network.awaitSuccess
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.Jsoup
import uy.kohesive.injekt.injectLazy

@Source
abstract class Anv : AniSource() {

    override val supportsLatest = true

    private val json: Json by injectLazy()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Referer", "$baseUrl/")
        .set("Origin", baseUrl)

    override fun getFilterList(): AnimeFilterList = AnvFilters.getFilterList()

    private suspend fun catalogPost(operation: String, variables: CatalogVariables): CatalogResponse {
        val body = json.encodeToString(CatalogRequest(operation, variables))
            .toRequestBody(jsonMediaType)
        val reqHeaders = headersBuilder()
            .set("Accept", "application/json")
            .set("Content-Type", "application/json")
            .build()
        val response = client.newCall(POST("$baseUrl/api/catalog", reqHeaders, body))
            .awaitSuccess()
        return json.decodeFromString(response.body.string())
    }

    private fun AnvMedia.toSAnime(): SAnime = SAnime.create().apply {
        url = slug
        title = this@toSAnime.title?.preferred().orEmpty()
        thumbnail_url = coverImage?.extraLarge ?: coverImage?.large
    }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val res = catalogPost(
            operation = "PopularAnime",
            variables = CatalogVariables(page = page, perPage = PER_PAGE),
        )
        val list = res.data?.Page?.media.orEmpty().map { it.toSAnime() }
        return AnimesPage(list, list.size >= PER_PAGE)
    }

    // ============================== Latest ================================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        if (page > 1) return AnimesPage(emptyList(), false)
        val response = client.newCall(GET("$baseUrl/api/recent-episodes", headers)).awaitSuccess()
        val res = json.decodeFromString<RecentEpisodesResponse>(response.body.string())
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
        val res = if (trimmed.isNotEmpty() && !fv.hasAnyFilter() && fv.sort == null) {
            catalogPost(
                operation = "SearchAnime",
                variables = CatalogVariables(search = trimmed, page = page, perPage = PER_PAGE),
            )
        } else {
            catalogPost(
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
        }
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
        val res = catalogPost(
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
        // Visit episode page and explicitly extract the shiro_watch session cookie
        // so both /api/episode and ExoPlayer HLS requests send it reliably.
        val pageResp = client.newCall(GET(epPageUrl, headers)).awaitSuccess()
        val cookieHeader = pageResp.headers.values("Set-Cookie")
            .map { it.substringBefore(";").trim() }
            .filter { it.isNotEmpty() }
            .joinToString("; ")
        pageResp.close()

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

        val response = client.newCall(POST("$baseUrl/api/episode", epHeaders, body)).awaitSuccess()
        val apiRes = json.decodeFromString<EpisodeApiResponse>(response.body.string())
        if (apiRes.status != "ready") return emptyList()

        val videoHeaders = headersBuilder()
            .set("Referer", epPageUrl)
            .set("Origin", baseUrl)
            .apply {
                if (cookieHeader.isNotEmpty()) set("Cookie", cookieHeader)
            }
            .build()

        // Group Sub & Dub together under ONE Hoster folder per server name.
        // Inside each Hoster, videoTitle shows only variant + quality (no server name).
        val serverVideos = LinkedHashMap<String, MutableList<Video>>()
        val serverUrls = LinkedHashMap<String, String>()

        apiRes.variants.forEach { variant ->
            val variantLabel = variant.label.ifBlank { variant.id.replaceFirstChar { it.uppercase() } }
            variant.sources.forEach { source ->
                if (source.url.isBlank()) return@forEach
                val serverName = source.label.ifBlank { "Server" }
                val streamUrl = if (source.url.startsWith("http")) source.url else "$baseUrl${source.url}"
                val tracks = source.tracks.mapNotNull { track ->
                    if (track.src.isBlank()) return@mapNotNull null
                    val subUrl = if (track.src.startsWith("http")) track.src else "$baseUrl${track.src}"
                    Track(subUrl, track.label.ifBlank { track.language.ifBlank { "Subtitle" } })
                }
                val videos = runCatching {
                    playlistUtils.extractFromHls(
                        playlistUrl = streamUrl,
                        referer = epPageUrl,
                        masterHeaders = videoHeaders,
                        videoHeaders = videoHeaders,
                        videoNameGen = { quality -> "$variantLabel - $quality" },
                        subtitleList = tracks,
                    )
                }.getOrDefault(emptyList())
                if (videos.isEmpty()) return@forEach
                serverUrls.putIfAbsent(serverName, streamUrl)
                serverVideos.getOrPut(serverName) { mutableListOf() }.addAll(videos)
            }
        }

        return serverVideos.map { (serverName, videos) ->
            Hoster(
                hosterUrl = serverUrls[serverName].orEmpty(),
                hosterName = serverName,
                videoList = videos,
                lazy = false,
            )
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = hoster.videoList ?: emptyList()

    companion object {
        private const val PER_PAGE = 24
    }
}
