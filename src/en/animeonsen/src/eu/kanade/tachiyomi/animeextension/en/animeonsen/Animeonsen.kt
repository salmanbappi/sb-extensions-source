package eu.kanade.tachiyomi.animeextension.en.animeonsen

import android.util.Base64
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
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
import java.net.URLDecoder

@Source
abstract class Animeonsen : AniSource() {

    override val supportsLatest = true

    private val json: Json by injectLazy()
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private var cachedApiToken: String? = null
    private var cachedSearchToken: String? = null

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Referer", "$baseUrl/")
        .set("Origin", baseUrl)

    private suspend fun ensureSession(forceRefresh: Boolean = false) {
        if (!forceRefresh && !cachedApiToken.isNullOrBlank() && !cachedSearchToken.isNullOrBlank()) {
            return
        }
        val response = client.newCall(GET(baseUrl, headers)).awaitSuccess()
        val setCookies = response.headers.values("Set-Cookie")
        val rawSession = setCookies
            .firstOrNull { it.startsWith("ao.session=") }
            ?.substringAfter("ao.session=")
            ?.substringBefore(";")
            ?.let { URLDecoder.decode(it, "UTF-8") }

        if (!rawSession.isNullOrBlank()) {
            val decodedBytes = Base64.decode(rawSession, Base64.DEFAULT)
            val decodedStr = String(decodedBytes, Charsets.UTF_8)
            cachedApiToken = decodedStr.map { (it.code + 1).toChar() }.joinToString("")
        }

        val doc = Jsoup.parse(response.body.string())
        val searchToken = doc.selectFirst("meta[name=ao-search-token]")?.attr("content")
        if (!searchToken.isNullOrBlank()) {
            cachedSearchToken = searchToken
        }
    }

    private suspend fun apiGet(path: String, retryOn401: Boolean = true): String {
        ensureSession()
        val token = cachedApiToken.orEmpty()
        val reqHeaders = headersBuilder()
            .set("Authorization", "Bearer $token")
            .build()
        val response = client.newCall(GET("$API_ORIGIN$path", reqHeaders)).execute()
        if (response.code == 401 && retryOn401) {
            response.close()
            ensureSession(forceRefresh = true)
            return apiGet(path, retryOn401 = false)
        }
        if (!response.isSuccessful) {
            val code = response.code
            response.close()
            throw Exception("AnimeOnsen API HTTP $code for $path")
        }
        return response.use { it.body.string() }
    }

    private fun AoContentItem.toSAnime(): SAnime = SAnime.create().apply {
        url = contentId
        title = contentTitleEn.ifBlank { contentTitle }
        thumbnail_url = "$API_ORIGIN/v4/image/210x300/$contentId"
    }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val start = (page - 1) * PAGE_SIZE
        val body = apiGet("/v4/content/index?start=$start&limit=$PAGE_SIZE")
        val res = json.decodeFromString<AoContentIndexResponse>(body)
        val list = res.content.map { it.toSAnime() }
        val hasNext = res.cursor?.next == true || list.size >= PAGE_SIZE
        return AnimesPage(list, hasNext)
    }

    // ============================== Latest ================================
    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        return getPopularAnime(page)
    }

    // ============================== Search ================================
    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return getPopularAnime(page)

        ensureSession()
        val searchToken = cachedSearchToken.orEmpty()
        val offset = (page - 1) * PAGE_SIZE
        val payload = json.encodeToString(AoSearchRequest(q = trimmed, limit = PAGE_SIZE, offset = offset))
            .toRequestBody(jsonMediaType)
        val reqHeaders = headersBuilder()
            .set("Authorization", "Bearer $searchToken")
            .set("Content-Type", "application/json")
            .build()
        val response = client.newCall(
            POST("$SEARCH_ORIGIN/indexes/content/search", reqHeaders, payload),
        ).awaitSuccess()
        val res = json.decodeFromString<AoSearchResponse>(response.body.string())
        val list = res.hits.map { it.toSAnime() }
        val hasNext = offset + list.size < res.estimatedTotalHits
        return AnimesPage(list, hasNext)
    }

    // ===================== Anime Details & Episodes =======================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val contentId = anime.url.substringAfterLast("/").substringBefore("?")

        val updatedAnime = if (fetchDetails) {
            val extBody = apiGet("/v4/content/$contentId/extensive")
            val ext = json.decodeFromString<AoExtensiveResponse>(extBody)
            SAnime.create().apply {
                url = ext.contentId.ifBlank { contentId }
                title = ext.contentTitleEn.ifBlank { ext.contentTitle }
                thumbnail_url = "$API_ORIGIN/v4/image/210x300/$url"
                description = ext.malData?.synopsis?.trim()
                genre = ext.malData?.genres?.joinToString(", ") { it.name }?.ifBlank { null }
                author = ext.malData?.studios?.joinToString(", ") { it.name }?.ifBlank { null }
                status = when (ext.malData?.status?.lowercase()) {
                    "currently airing" -> SAnime.ONGOING
                    "finished airing" -> SAnime.COMPLETED
                    else -> SAnime.UNKNOWN
                }
            }
        } else {
            anime
        }

        val updatedEpisodes = if (fetchEpisodes) {
            val epsBody = apiGet("/v4/content/$contentId/episodes")
            val epsMap = json.decodeFromString<Map<String, AoEpisodeInfo>>(epsBody)
            epsMap.entries
                .sortedByDescending { it.key.toFloatOrNull() ?: 0f }
                .map { (epNumStr, info) ->
                    val epNum = epNumStr.toFloatOrNull() ?: 1f
                    val epTitle = info.titleEn?.takeIf { it.isNotBlank() }
                        ?: info.titleJp?.takeIf { it.isNotBlank() }
                    SEpisode.create().apply {
                        episode_number = epNum
                        name = if (epTitle != null) "Episode $epNumStr - $epTitle" else "Episode $epNumStr"
                        url = "$contentId|$epNumStr"
                    }
                }
        } else {
            episodes
        }

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    // ========================= Hosters & Videos ===========================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val parts = episode.url.split("|")
        if (parts.size < 2) return emptyList()
        val contentId = parts[0]
        val epNumStr = parts[1]

        val body = apiGet("/v4/content/$contentId/video/$epNumStr")
        val res = json.decodeFromString<AoVideoResponse>(body)
        val streamUrl = res.uri?.stream?.takeIf { it.isNotBlank() } ?: return emptyList()

        val tracks = res.uri.subtitles.entries
            .sortedBy { if (it.key.startsWith("en")) 0 else 1 }
            .map { (lang, subUrl) -> Track(subUrl, lang) }

        val video = Video(
            videoUrl = streamUrl,
            videoTitle = "AnimeOnsen - DASH",
            headers = headers,
            subtitleTracks = tracks,
        )

        return listOf(
            Hoster(
                hosterUrl = streamUrl,
                hosterName = "AnimeOnsen (DASH)",
                videoList = listOf(video),
                lazy = false,
            ),
        )
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        return hoster.videoList ?: emptyList()
    }

    companion object {
        private const val API_ORIGIN = "https://api.animeonsen.xyz"
        private const val SEARCH_ORIGIN = "https://search.animeonsen.xyz"
        private const val PAGE_SIZE = 30
    }
}
