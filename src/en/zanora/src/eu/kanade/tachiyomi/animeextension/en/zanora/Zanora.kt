package eu.kanade.tachiyomi.animeextension.en.zanora

import android.content.SharedPreferences
import androidx.preference.ListPreference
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
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.bodyString
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parseAs
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody

@Source
abstract class Zanora :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences: SharedPreferences by getPreferencesLazy()
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }
    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Referer", "$baseUrl/")
        .set("User-Agent", DEFAULT_UA)

    private suspend fun queryAniList(query: String, variables: JsonObject): AniListResponse {
        val payload = buildJsonObject {
            put("query", query)
            put("variables", variables)
        }
        val body = json.encodeToString(payload).toRequestBody(JSON_MEDIA_TYPE)
        val reqHeaders = headers.newBuilder()
            .set("Accept", "application/json")
            .set("Content-Type", "application/json")
            .build()
        return client.post(ANILIST_GRAPHQL, reqHeaders, body).parseAs<AniListResponse>(json)
    }

    private fun AniListMedia.toSAnime(): SAnime = SAnime.create().apply {
        val mediaTitle = this@toSAnime.title
        val displayTitle = mediaTitle.english?.takeIf { it.isNotBlank() }
            ?: mediaTitle.romaji?.takeIf { it.isNotBlank() }
            ?: mediaTitle.native.orEmpty()
        this.title = displayTitle
        this.url = "/anime/$id"
        this.thumbnail_url = coverImage?.extraLarge ?: coverImage?.large
        this.genre = genres.takeIf { it.isNotEmpty() }?.joinToString(", ")
        this.description = description?.replace(HTML_TAG_REGEX, "")?.trim()
        this.status = when (this@toSAnime.status) {
            "RELEASING" -> SAnime.ONGOING
            "FINISHED" -> SAnime.COMPLETED
            "NOT_YET_RELEASED" -> SAnime.ONGOING
            else -> SAnime.UNKNOWN
        }
    }

    private suspend fun fetchListing(page: Int, sort: String, search: String? = null): AnimesPage {
        val variables = buildJsonObject {
            put("page", page)
            put("perPage", PER_PAGE)
            put("sort", Json.parseToJsonElement("[\"$sort\"]"))
            if (!search.isNullOrBlank()) {
                put("search", search)
            }
        }
        val data = queryAniList(LISTING_QUERY, variables).data?.page
            ?: return AnimesPage(emptyList(), false)
        val animes = data.media.map { it.toSAnime() }
        val hasNext = data.pageInfo?.hasNextPage == true
        return AnimesPage(animes, hasNext)
    }

    // ============================== Popular ===============================
    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchListing(page, "POPULARITY_DESC")

    // ============================== Latest ================================
    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchListing(page, "UPDATED_AT_DESC")

    // ============================== Search ================================
    override suspend fun getSearchAnime(
        page: Int,
        query: String,
        filters: AnimeFilterList,
    ): AnimesPage {
        val sortFilter = filters.filterIsInstance<SortFilter>().firstOrNull()
        val sort = sortFilter?.toSortValue() ?: "POPULARITY_DESC"
        return fetchListing(page, sort, query.trim().takeIf { it.isNotEmpty() })
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SortFilter(),
    )

    private class SortFilter :
        AnimeFilter.Select<String>(
            "Sort By",
            SORT_OPTIONS.map { it.first }.toTypedArray(),
        ) {
        fun toSortValue(): String = SORT_OPTIONS[state].second
    }

    // ===================== Anime Details & Episodes =======================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val anilistId = anime.url.substringAfterLast("/").toIntOrNull()
            ?: return SAnimeUpdate(anime, episodes)

        val media = if (fetchDetails || fetchEpisodes) {
            runCatching {
                queryAniList(DETAIL_QUERY, buildJsonObject { put("id", anilistId) }).data?.media
            }.getOrNull()
        } else {
            null
        }

        val updatedAnime = if (fetchDetails && media != null) {
            media.toSAnime()
        } else {
            anime
        }

        val updatedEpisodes = if (fetchEpisodes) {
            buildEpisodes(anilistId, media)
        } else {
            episodes
        }

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private suspend fun buildEpisodes(anilistId: Int, media: AniListMedia?): List<SEpisode> {
        val mapping = runCatching {
            client.get("$ANIZIP_API$anilistId", headers).parseAs<AniZipResponse>(json)
        }.getOrNull()

        val epObjects = mapping?.episodes.orEmpty()
        val total = maxOf(
            media?.nextAiringEpisode?.episode?.minus(1) ?: 0,
            media?.episodes ?: 0,
            epObjects.keys.mapNotNull { it.toIntOrNull() }.maxOrNull() ?: 0,
        )

        if (total <= 0) return emptyList()

        return (total downTo 1).map { epNum ->
            val info = epObjects[epNum.toString()]?.jsonObject
            val titleObj = info?.get("title")?.jsonObject
            val epTitle = titleObj?.get("en")?.jsonPrimitive?.contentOrNull
                ?: titleObj?.get("ja")?.jsonPrimitive?.contentOrNull
            SEpisode.create().apply {
                url = "/anime/$anilistId/watch/$epNum"
                episode_number = epNum.toFloat()
                name = if (!epTitle.isNullOrBlank()) "Episode $epNum: $epTitle" else "Episode $epNum"
                date_upload = info?.get("airDateUtc")?.jsonPrimitive?.contentOrNull
                    ?.let(::parseIsoDate) ?: 0L
            }
        }
    }

    private fun parseIsoDate(raw: String): Long = runCatching {
        java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.parse(raw.take(19))?.time ?: 0L
    }.getOrDefault(0L)

    // ========================= Hosters & Videos ===========================
    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val match = WATCH_PATH_REGEX.find(episode.url) ?: return emptyList()
        val anilistId = match.groupValues[1]
        val epNum = match.groupValues[2]

        val preferredAudio = preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT) ?: PREF_AUDIO_DEFAULT
        val tracks = if (preferredAudio == "dub") listOf("dub", "sub") else listOf("sub", "dub")
        val targets = tracks.flatMap { track ->
            listOf(
                Triple("Lunaris P1", track, "https://player.lunaris.live/embed/ani/$anilistId/$epNum?track=$track&player=1"),
                Triple("Lunaris P2", track, "https://player.lunaris.live/embed/ani/$anilistId/$epNum?track=$track&player=2"),
            )
        }

        val embedHeaders = headers.newBuilder()
            .set("Referer", "$baseUrl/")
            .set("User-Agent", DEFAULT_UA)
            .build()

        return targets.parallelCatchingFlatMap { (serverName, track, embedUrl) ->
            val html = runCatching {
                client.get(embedUrl, embedHeaders).bodyString()
            }.getOrNull() ?: return@parallelCatchingFlatMap emptyList()

            val m3u8Url = M3U8_REGEX.find(html)?.value ?: return@parallelCatchingFlatMap emptyList()
            val subTracks = VTT_REGEX.findAll(html)
                .map { it.value }
                .filterNot { it.contains("thumbnails.vtt", ignoreCase = true) }
                .distinct()
                .mapIndexed { idx, subUrl ->
                    Track(url = subUrl, lang = if (idx == 0) "English" else "Subtitle ${idx + 1}")
                }
                .toList()

            val streamHeaders = headers.newBuilder()
                .set("Referer", "https://player.lunaris.live/")
                .set("User-Agent", DEFAULT_UA)
                .build()

            val videos = runCatching {
                playlistUtils.extractFromHls(
                    playlistUrl = m3u8Url,
                    referer = "https://player.lunaris.live/",
                    masterHeaders = streamHeaders,
                    videoHeaders = streamHeaders,
                    subtitleList = subTracks,
                    videoNameGen = { q -> "${track.uppercase()} - $q" },
                )
            }.getOrDefault(
                listOf(
                    Video(
                        videoUrl = m3u8Url,
                        videoTitle = "${track.uppercase()} - Auto",
                        headers = streamHeaders,
                        subtitleTracks = subTracks,
                    ),
                ),
            )

            if (videos.isEmpty()) {
                emptyList()
            } else {
                listOf(Hoster(hosterName = "$serverName (${track.uppercase()})", videoList = videos))
            }
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = hoster.videoList ?: emptyList()

    // ============================ Settings ================================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = arrayOf("1080p", "720p", "480p", "360p")
            entryValues = arrayOf("1080p", "720p", "480p", "360p")
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.let(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = arrayOf("Lunaris P1", "Lunaris P2")
            entryValues = arrayOf("Lunaris P1", "Lunaris P2")
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
        }.let(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_AUDIO_KEY
            title = "Preferred audio"
            entries = arrayOf("Sub", "Dub")
            entryValues = arrayOf("sub", "dub")
            setDefaultValue(PREF_AUDIO_DEFAULT)
            summary = "%s"
        }.let(screen::addPreference)
    }

    @Serializable
    private data class AniListResponse(
        val data: AniListData? = null,
    )

    @Serializable
    private data class AniListData(
        @SerialName("Page") val page: AniListPage? = null,
        @SerialName("Media") val media: AniListMedia? = null,
    )

    @Serializable
    private data class AniListPage(
        val pageInfo: AniListPageInfo? = null,
        val media: List<AniListMedia> = emptyList(),
    )

    @Serializable
    private data class AniListPageInfo(
        val hasNextPage: Boolean = false,
    )

    @Serializable
    private data class AniListMedia(
        val id: Int = 0,
        val title: AniListTitle = AniListTitle(),
        val coverImage: AniListCover? = null,
        val description: String? = null,
        val genres: List<String> = emptyList(),
        val status: String? = null,
        val episodes: Int? = null,
        val nextAiringEpisode: AniListNextAiring? = null,
    )

    @Serializable
    private data class AniListTitle(
        val romaji: String? = null,
        val english: String? = null,
        val native: String? = null,
    )

    @Serializable
    private data class AniListCover(
        val extraLarge: String? = null,
        val large: String? = null,
    )

    @Serializable
    private data class AniListNextAiring(
        val episode: Int? = null,
    )

    @Serializable
    private data class AniZipResponse(
        val episodes: Map<String, JsonElement>? = null,
    )

    companion object {
        private const val ANILIST_GRAPHQL = "https://graphql.anilist.co"
        private const val ANIZIP_API = "https://api.ani.zip/mappings?anilist_id="
        private const val PER_PAGE = 24
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val DEFAULT_UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

        private val WATCH_PATH_REGEX = Regex("""/anime/(\d+)/watch/(\d+)""")
        private val M3U8_REGEX = Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""")
        private val VTT_REGEX = Regex("""https?://[^\s"'<>\\]+\.vtt[^\s"'<>\\]*""")
        private val HTML_TAG_REGEX = Regex("<[^>]+>")

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = "Lunaris P1"
        private const val PREF_AUDIO_KEY = "pref_audio"
        private const val PREF_AUDIO_DEFAULT = "sub"

        private val SORT_OPTIONS = listOf(
            "Popular" to "POPULARITY_DESC",
            "Trending" to "TRENDING_DESC",
            "Latest" to "UPDATED_AT_DESC",
            "Score" to "SCORE_DESC",
        )

        private const val LISTING_QUERY = """
            query (${'$'}page: Int, ${'$'}perPage: Int, ${'$'}sort: [MediaSort], ${'$'}search: String) {
              Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                pageInfo { hasNextPage }
                media(type: ANIME, sort: ${'$'}sort, search: ${'$'}search, isAdult: false) {
                  id
                  title { romaji english native }
                  coverImage { extraLarge large }
                  genres
                  status
                  description
                  episodes
                }
              }
            }
        """

        private const val DETAIL_QUERY = """
            query (${'$'}id: Int) {
              Media(id: ${'$'}id, type: ANIME) {
                id
                title { romaji english native }
                coverImage { extraLarge large }
                genres
                status
                description
                episodes
                nextAiringEpisode { episode }
              }
            }
        """
    }
}
