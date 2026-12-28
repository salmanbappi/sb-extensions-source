package eu.kanade.tachiyomi.animeextension.en.zanora

import android.content.SharedPreferences
import androidx.preference.ListPreference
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
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.model.VideoThumbnails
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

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
    private val thumbnailVttByVideoUrl = ConcurrentHashMap<String, String>()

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
        this.author = studios?.nodes?.mapNotNull { it.name?.takeIf(String::isNotBlank) }
            ?.takeIf { it.isNotEmpty() }?.joinToString(", ")
        this.description = buildDescription(this@toSAnime)
        this.status = when (this@toSAnime.status) {
            "RELEASING" -> SAnime.ONGOING
            "FINISHED" -> SAnime.COMPLETED
            "NOT_YET_RELEASED" -> SAnime.ONGOING
            "CANCELLED" -> SAnime.CANCELLED
            "HIATUS" -> SAnime.ON_HIATUS
            else -> SAnime.UNKNOWN
        }
    }

    private fun buildDescription(media: AniListMedia): String {
        val cleanSynopsis = media.description
            ?.replace("<br>", "\n", ignoreCase = true)
            ?.replace("<br/>", "\n", ignoreCase = true)
            ?.replace("<br />", "\n", ignoreCase = true)
            ?.replace(HTML_TAG_REGEX, "")
            ?.replace("&amp;", "&")
            ?.replace("&quot;", "\"")
            ?.replace("&#039;", "'")
            ?.trim()
            .orEmpty()
        val metaLines = buildList {
            media.title.romaji?.takeIf { it.isNotBlank() && it != media.title.english }?.let { add("Romaji: $it") }
            media.title.native?.takeIf { it.isNotBlank() }?.let { add("Native: $it") }
            media.format?.takeIf { it.isNotBlank() }?.let { add("Format: ${it.replace('_', ' ')}") }
            media.episodes?.let { add("Episodes: $it") }
            media.duration?.let { add("Duration: ${it}m") }
            media.averageScore?.let { add("Score: $it/100") }
            val seasonText = listOfNotNull(media.season?.lowercase()?.replaceFirstChar(Char::uppercase), media.seasonYear?.toString()).joinToString(" ")
            if (seasonText.isNotBlank()) add("Season: $seasonText")
            media.studios?.nodes?.mapNotNull { it.name?.takeIf(String::isNotBlank) }?.takeIf { it.isNotEmpty() }
                ?.let { add("Studio: ${it.joinToString(", ")}") }
            media.source?.takeIf { it.isNotBlank() }?.let { add("Source: ${it.replace('_', ' ').lowercase().replaceFirstChar(Char::uppercase)}") }
        }
        return if (metaLines.isEmpty()) {
            cleanSynopsis
        } else if (cleanSynopsis.isBlank()) {
            metaLines.joinToString("\n")
        } else {
            "$cleanSynopsis\n\n${metaLines.joinToString("\n")}"
        }
    }

    private suspend fun fetchListing(
        page: Int,
        sort: String,
        search: String? = null,
        genre: String? = null,
        format: String? = null,
        status: String? = null,
        season: String? = null,
        seasonYear: Int? = null,
    ): AnimesPage {
        val variables = buildJsonObject {
            put("page", page)
            put("perPage", PER_PAGE)
            put("sort", Json.parseToJsonElement("[\"$sort\"]"))
            if (!search.isNullOrBlank()) put("search", search)
            if (!genre.isNullOrBlank()) put("genre", genre)
            if (!format.isNullOrBlank()) put("format", format)
            if (!status.isNullOrBlank()) put("status", status)
            if (!season.isNullOrBlank()) put("season", season)
            if (seasonYear != null) put("seasonYear", seasonYear)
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
        val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.toValue() ?: "TRENDING_DESC"
        val genre = filters.filterIsInstance<GenreFilter>().firstOrNull()?.toValue()?.takeIf { it.isNotBlank() }
        val format = filters.filterIsInstance<FormatFilter>().firstOrNull()?.toValue()?.takeIf { it.isNotBlank() }
        val status = filters.filterIsInstance<StatusFilter>().firstOrNull()?.toValue()?.takeIf { it.isNotBlank() }
        val season = filters.filterIsInstance<SeasonFilter>().firstOrNull()?.toValue()?.takeIf { it.isNotBlank() }
        val year = filters.filterIsInstance<YearFilter>().firstOrNull()?.state?.trim()?.toIntOrNull()
        return fetchListing(
            page = page,
            sort = sort,
            search = query.trim().takeIf { it.isNotEmpty() },
            genre = genre,
            format = format,
            status = status,
            season = season,
            seasonYear = year,
        )
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        GenreFilter(),
        FormatFilter(),
        StatusFilter(),
        SeasonFilter(),
        YearFilter(),
        SortFilter(),
    )

    private open class SelectFilter(
        name: String,
        private val vals: List<Pair<String, String>>,
    ) : AnimeFilter.Select<String>(name, vals.map { it.first }.toTypedArray()) {
        fun toValue(): String = vals[state].second
    }

    private class GenreFilter : SelectFilter("Genre", GENRE_OPTIONS)
    private class FormatFilter : SelectFilter("Format", FORMAT_OPTIONS)
    private class StatusFilter : SelectFilter("Status", STATUS_OPTIONS)
    private class SeasonFilter : SelectFilter("Season", SEASON_OPTIONS)
    private class YearFilter : AnimeFilter.Text("Year", "")
    private class SortFilter : SelectFilter("Sort", SORT_OPTIONS)

    // ===================== Anime Details & Episodes =======================
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val anilistId = anime.url.substringAfterLast("/").substringBefore("?").toIntOrNull()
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
            buildEpisodes(anilistId, media, updatedAnime.title)
        } else {
            episodes
        }

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private suspend fun buildEpisodes(anilistId: Int, media: AniListMedia?, fallbackTitle: String): List<SEpisode> {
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

        val searchTitle = (media?.title?.english?.takeIf { it.isNotBlank() } ?: media?.title?.romaji ?: fallbackTitle).trim()
        val encodedTitle = URLEncoder.encode(searchTitle, "UTF-8")

        return (total downTo 1).map { epNum ->
            val info = epObjects[epNum.toString()]?.jsonObject
            val titleObj = info?.get("title")?.jsonObject
            val epTitle = titleObj?.get("en")?.jsonPrimitive?.contentOrNull
                ?: titleObj?.get("ja")?.jsonPrimitive?.contentOrNull
            SEpisode.create().apply {
                url = "/anime/$anilistId/watch/$epNum?title=$encodedTitle"
                episode_number = epNum.toFloat()
                name = if (!epTitle.isNullOrBlank()) "Episode $epNum: $epTitle" else "Episode $epNum"
                summary = info?.get("summary")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    ?: info?.get("overview")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                preview_url = info?.get("image")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                date_upload = info?.get("airDateUtc")?.jsonPrimitive?.contentOrNull?.let(::parseIsoDate)
                    ?: info?.get("airDate")?.jsonPrimitive?.contentOrNull?.let(::parseShortDate)
                    ?: 0L
            }
        }
    }

    private fun parseShortDate(raw: String): Long = runCatching {
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("UTC")
        }.parse(raw.take(10))?.time ?: 0L
    }.getOrDefault(0L)

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val anilistId = anime.url.substringAfterLast("/").substringBefore("?").toIntOrNull()
            ?: return emptyList()
        val media = runCatching {
            queryAniList(RELATED_QUERY, buildJsonObject { put("id", anilistId) }).data?.media
        }.getOrNull() ?: return emptyList()

        val relatedAnimes = media.relations?.edges.orEmpty()
            .mapNotNull { it.node }
            .filter { it.type.equals("ANIME", ignoreCase = true) && it.id > 0 }
            .distinctBy { it.id }
            .map { it.toSAnime() }

        val recommendedAnimes = media.recommendations?.nodes.orEmpty()
            .mapNotNull { it.mediaRecommendation }
            .filter { it.type.equals("ANIME", ignoreCase = true) && it.id > 0 }
            .distinctBy { it.id }
            .map { it.toSAnime() }

        return buildList {
            if (relatedAnimes.isNotEmpty()) add(Related("Related", relatedAnimes))
            if (recommendedAnimes.isNotEmpty()) add(Related("Recommendations", recommendedAnimes))
        }
    }

    override suspend fun fetchVideoThumbnails(video: Video): VideoThumbnails? {
        val vttUrl = thumbnailVttByVideoUrl[video.videoUrl] ?: return null
        val thumbHeaders = headers.newBuilder()
            .set("Referer", "https://player.lunaris.live/")
            .set("User-Agent", DEFAULT_UA)
            .build()
        return runCatching {
            VideoThumbnails.fromVtt(client.get(vttUrl, thumbHeaders))
        }.getOrNull()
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
        val epNum = match.groupValues[2].toIntOrNull() ?: return emptyList()
        val titleParam = "$baseUrl${episode.url}".toHttpUrlOrNull()?.queryParameter("title").orEmpty()

        val preferredAudio = preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT) ?: PREF_AUDIO_DEFAULT
        val preferredServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT
        val preferredQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        val excludedServers = preferences.getStringSet(PREF_EXCLUDED_SERVERS_KEY, emptySet()).orEmpty()
        val excludedAudio = preferences.getStringSet(PREF_EXCLUDED_AUDIO_KEY, emptySet()).orEmpty()

        // Preferred settings only SORT (never remove). Only explicit Excluded settings hide servers or audio tracks.
        val serverDefs = listOf(
            SERVER_LUNARIS_1 to suspend { fetchLunarisServer(anilistId, epNum, "1", excludedAudio) },
            SERVER_LUNARIS_2 to suspend { fetchLunarisServer(anilistId, epNum, "2", excludedAudio) },
            SERVER_MULTI_HINDI to suspend { fetchMultiHindiServer(titleParam, epNum) },
        )
        val activeServers = serverDefs.filterNot { (name, _) -> name in excludedServers }
            .ifEmpty { serverDefs }

        // Dedupe by (videoTitle, videoUrl) so separated audio tracks sharing the same master variant URL are kept
        val rawHosters = activeServers.parallelCatchingFlatMap { (serverName, fetcher) ->
            val videos = fetcher()
            if (videos.isEmpty()) emptyList() else listOf(serverName to videos.distinctBy { "${it.videoTitle}|${it.videoUrl}" })
        }

        val hosters = rawHosters.mapNotNull { (serverName, videos) ->
            val filtered = if (excludedAudio.isEmpty()) {
                videos
            } else {
                videos.filterNot { video -> excludedAudio.any { lang -> matchesAudio(video, lang) } }
            }
            if (filtered.isEmpty()) {
                null
            } else {
                Hoster(
                    hosterName = serverName,
                    videoList = sortVideos(filtered, preferredQuality, preferredAudio),
                )
            }
        }

        // Fallback to unfiltered hosters only if exclusions would leave zero playable streams
        val finalHosters = hosters.ifEmpty {
            rawHosters.map { (serverName, videos) ->
                Hoster(
                    hosterName = serverName,
                    videoList = sortVideos(videos, preferredQuality, preferredAudio),
                )
            }
        }

        return finalHosters
            .distinctBy { it.hosterName }
            .sortedByDescending { it.hosterName.equals(preferredServer, ignoreCase = true) }
    }

    private suspend fun fetchLunarisServer(
        anilistId: String,
        epNum: Int,
        playerNum: String,
        excludedAudio: Set<String>,
    ): List<Video> {
        val tracksToFetch = buildList {
            if ("japanese" !in excludedAudio) add("sub")
            if ("english" !in excludedAudio) add("dub")
        }
        if (tracksToFetch.isEmpty()) return emptyList()

        val embedHeaders = headers.newBuilder()
            .set("Referer", "$baseUrl/")
            .set("User-Agent", DEFAULT_UA)
            .build()

        suspend fun fetchTrack(track: String): Pair<Boolean, List<Video>> {
            val audioLabel = if (track == "dub") "English" else "Japanese"
            val embedUrl = "https://player.lunaris.live/embed/ani/$anilistId/$epNum?track=$track&player=$playerNum"
            val html = runCatching {
                client.get(embedUrl, embedHeaders).bodyString()
            }.getOrNull() ?: return false to emptyList()

            val m3u8Url = M3U8_REGEX.find(html)?.value ?: return false to emptyList()
            val allVtts = VTT_REGEX.findAll(html).map { it.value }.distinct().toList()
            val thumbsVtt = allVtts.firstOrNull { it.contains("thumbnails.vtt", ignoreCase = true) }
            val subTracks = allVtts
                .filterNot { it.contains("thumbnails.vtt", ignoreCase = true) }
                .mapIndexed { idx, subUrl ->
                    Track(url = subUrl, lang = if (idx == 0) "English" else "Subtitle ${idx + 1}")
                }

            val streamHeaders = headers.newBuilder()
                .set("Referer", "https://player.lunaris.live/")
                .set("User-Agent", DEFAULT_UA)
                .build()

            val (hasMultiAudio, videos) = expandHlsVideos(
                streamUrl = m3u8Url,
                referer = "https://player.lunaris.live/",
                streamHeaders = streamHeaders,
                fallbackAudioLabel = audioLabel,
                subtitleTracks = subTracks,
            )
            if (!thumbsVtt.isNullOrBlank()) {
                videos.forEach { v -> thumbnailVttByVideoUrl[v.videoUrl] = thumbsVtt }
            }
            return hasMultiAudio to videos
        }

        // Fetch sub and dub in parallel; if either returns a multi-audio HLS master playlist (#EXT-X-MEDIA:TYPE=AUDIO),
        // prefer that expanded list so we don't duplicate tracks when both embed URLs point to the same multi-audio source.
        val results = tracksToFetch.parallelCatchingFlatMap { track ->
            val (hasMulti, videos) = fetchTrack(track)
            if (videos.isEmpty()) emptyList() else listOf(Triple(track, hasMulti, videos))
        }
        val multiAudioResult = results.firstOrNull { it.second }
        if (multiAudioResult != null) {
            return multiAudioResult.third
        }
        return results.flatMap { it.third }
    }

    private suspend fun fetchMultiHindiServer(
        title: String,
        epNum: Int,
    ): List<Video> {
        if (title.isBlank()) return emptyList()

        val apiHeaders = headers.newBuilder()
            .set("Accept", "application/json")
            .set("Referer", "$baseUrl/")
            .set("User-Agent", DEFAULT_UA)
            .build()

        val encoded = URLEncoder.encode(title, "UTF-8")
        val searchRes = runCatching {
            client.get("$MULTI_API/search?q=$encoded&page=1&limit=10", apiHeaders)
                .parseAs<MultiSearchResponse>(json)
        }.getOrNull() ?: return emptyList()

        val normalized = title.normalizeTitle()
        val candidates = searchRes.items
        val match = candidates.firstOrNull { it.title.orEmpty().normalizeTitle() == normalized }
            ?: candidates.firstOrNull {
                val cand = it.title.orEmpty().normalizeTitle()
                cand.contains(normalized) || normalized.contains(cand)
            }
            ?: candidates.firstOrNull()
            ?: return emptyList()

        val slug = match.slug?.takeIf { it.isNotBlank() } ?: return emptyList()
        val isMovie = match.type.equals("movie", ignoreCase = true)

        val extractUrl = if (isMovie) {
            "$MULTI_EMBED/player/extract?movie=${URLEncoder.encode(slug, "UTF-8")}"
        } else {
            val seriesRes = runCatching {
                client.get("$MULTI_API/series/${URLEncoder.encode(slug, "UTF-8")}", apiHeaders)
                    .parseAs<MultiSeriesResponse>(json)
            }.getOrNull() ?: return emptyList()
            val ep = seriesRes.episodes.firstOrNull { it.episodeNumber == epNum }
                ?: return emptyList()
            ep.extractUrl?.takeIf { it.isNotBlank() }
                ?: ep.slug?.let { "$MULTI_EMBED/player/extract?episode=${URLEncoder.encode(it, "UTF-8")}" }
                ?: return emptyList()
        }

        val extracted = runCatching {
            client.get(extractUrl, apiHeaders).parseAs<MultiExtractResponse>(json)
        }.getOrNull() ?: return emptyList()

        val fallbackAudioLabel = extracted.defaultAudioOrder
            .firstOrNull()
            ?.toAudioLabel()
            ?: "Multi"

        return extracted.servers.parallelCatchingFlatMap { server ->
            val useProxied = !server.proxiedM3u8Url.isNullOrBlank()
            val streamUrl = if (useProxied) {
                server.proxiedM3u8Url
            } else {
                server.m3u8Url?.takeIf { it.isNotBlank() } ?: return@parallelCatchingFlatMap emptyList()
            }
            // proxy-multi.zanora.xyz requires Referer: https://multi.zanora.xyz/ (sending upstream ravok.buzz returns HTTP 403)
            val referer = if (useProxied) {
                "$MULTI_EMBED/"
            } else {
                server.referer?.takeIf { it.isNotBlank() } ?: "$MULTI_EMBED/"
            }
            val origin = referer.trimEnd('/')
            val streamHeaders = headers.newBuilder()
                .set("Referer", referer)
                .set("Origin", origin)
                .set("User-Agent", DEFAULT_UA)
                .build()

            expandHlsVideos(
                streamUrl = streamUrl,
                referer = referer,
                streamHeaders = streamHeaders,
                fallbackAudioLabel = fallbackAudioLabel,
            ).second
        }
    }

    private suspend fun expandHlsVideos(
        streamUrl: String,
        referer: String,
        streamHeaders: okhttp3.Headers,
        fallbackAudioLabel: String,
        subtitleTracks: List<Track> = emptyList(),
    ): Pair<Boolean, List<Video>> {
        val masterText = runCatching { client.get(streamUrl, streamHeaders).bodyString() }.getOrNull().orEmpty()
        val hlsAudioTracks = parseHlsAudioTracks(masterText)

        val baseVideos = runCatching {
            playlistUtils.extractFromHls(
                playlistUrl = streamUrl,
                referer = referer,
                masterHeaders = streamHeaders,
                videoHeaders = streamHeaders,
                subtitleList = subtitleTracks,
                videoNameGen = { q -> q },
            )
        }.getOrDefault(emptyList()).ifEmpty {
            listOf(
                Video(
                    videoUrl = streamUrl,
                    videoTitle = "Auto",
                    headers = streamHeaders,
                    subtitleTracks = subtitleTracks,
                ),
            )
        }

        // Expand one clean Video per (audioTrack x quality) so each entry has a single audio track
        return if (hlsAudioTracks.isNotEmpty()) {
            true to hlsAudioTracks.flatMap { audioTrack ->
                baseVideos.map { v ->
                    Video(
                        videoUrl = v.videoUrl,
                        videoTitle = "${audioTrack.lang} - ${v.videoTitle}",
                        headers = v.headers,
                        subtitleTracks = v.subtitleTracks,
                        audioTracks = listOf(audioTrack),
                    )
                }
            }
        } else {
            false to baseVideos.map { v ->
                Video(
                    videoUrl = v.videoUrl,
                    videoTitle = "$fallbackAudioLabel - ${v.videoTitle}",
                    headers = v.headers,
                    subtitleTracks = v.subtitleTracks,
                    audioTracks = v.audioTracks,
                )
            }
        }
    }

    private fun parseHlsAudioTracks(masterText: String): List<Track> = HLS_AUDIO_REGEX.findAll(masterText)
        .mapNotNull { match ->
            val attrs = match.groupValues[1]
            val uri = HLS_URI_ATTR.find(attrs)?.groupValues?.get(1)?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = HLS_NAME_ATTR.find(attrs)?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
                ?: HLS_LANG_ATTR.find(attrs)?.groupValues?.get(1)?.toAudioLabel()
                ?: "Audio"
            Track(url = uri, lang = name)
        }
        .distinctBy { it.url }
        .toList()

    private fun matchesAudio(video: Video, preferredAudio: String): Boolean {
        val label = (video.videoTitle + " " + video.audioTracks.joinToString(" ") { it.lang }).lowercase()
        return when (preferredAudio) {
            "japanese" -> label.contains("japanese") || label.contains("jpn") || label.contains("sub")
            "english" -> label.contains("english") || label.contains("eng") || label.contains("dub")
            "hindi" -> label.contains("hindi") || label.contains("hin")
            "tamil" -> label.contains("tamil") || label.contains("tam")
            "telugu" -> label.contains("telugu") || label.contains("tel")
            "bengali" -> label.contains("bengali") || label.contains("ben")
            "malayalam" -> label.contains("malayalam") || label.contains("mal")
            "kannada" -> label.contains("kannada") || label.contains("kan")
            else -> true
        }
    }

    private fun sortVideos(videos: List<Video>, preferredQuality: String, preferredAudio: String): List<Video> {
        fun audioGroupRank(video: Video): Int {
            val label = video.videoTitle.substringBefore(" - ").lowercase()
            if (preferredAudio != "all" && matchesAudio(video, preferredAudio)) return 0
            return when {
                label.contains("japanese") || label.contains("jpn") -> 1
                label.contains("english") || label.contains("eng") -> 2
                label.contains("hindi") || label.contains("hin") -> 3
                label.contains("tamil") || label.contains("tam") -> 4
                label.contains("telugu") || label.contains("tel") -> 5
                label.contains("bengali") || label.contains("ben") -> 6
                label.contains("malayalam") || label.contains("mal") -> 7
                label.contains("kannada") || label.contains("kan") -> 8
                else -> 9
            }
        }

        // Group by audio FIRST (preferred audio at front), THEN descending quality (1080p -> 720p -> 480p -> 360p -> 240p)
        return videos.sortedWith(
            compareBy<Video> { audioGroupRank(it) }
                .thenBy { it.videoTitle.substringBefore(" - ") }
                .thenByDescending { it.videoTitle.contains(preferredQuality, ignoreCase = true) }
                .thenByDescending { QUALITY_REGEX.find(it.videoTitle)?.groupValues?.get(1)?.toIntOrNull() ?: 0 },
        )
    }

    private fun String.normalizeTitle(): String = lowercase().replace(NON_ALNUM_REGEX, "")

    private fun String.toAudioLabel(): String = when (lowercase()) {
        "hin" -> "Hindi"
        "jpn" -> "Japanese"
        "eng" -> "English"
        "tam" -> "Tamil"
        "tel" -> "Telugu"
        "ben" -> "Bengali"
        "mal" -> "Malayalam"
        else -> replaceFirstChar { it.uppercase() }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = hoster.videoList ?: emptyList()

    // ============================ Settings ================================
    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = "Preferred quality"
            entries = arrayOf("1080p", "720p", "480p", "360p", "240p")
            entryValues = arrayOf("1080p", "720p", "480p", "360p", "240p")
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.let(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_SERVER_KEY
            title = "Preferred server"
            entries = arrayOf(SERVER_LUNARIS_1, SERVER_LUNARIS_2, SERVER_MULTI_HINDI)
            entryValues = arrayOf(SERVER_LUNARIS_1, SERVER_LUNARIS_2, SERVER_MULTI_HINDI)
            setDefaultValue(PREF_SERVER_DEFAULT)
            summary = "%s"
        }.let(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_AUDIO_KEY
            title = "Preferred audio"
            entries = AUDIO_ENTRIES
            entryValues = AUDIO_VALUES
            setDefaultValue(PREF_AUDIO_DEFAULT)
            summary = "%s"
        }.let(screen::addPreference)

        MultiSelectListPreference(screen.context).apply {
            key = PREF_EXCLUDED_SERVERS_KEY
            title = "Excluded servers"
            entries = arrayOf(SERVER_LUNARIS_1, SERVER_LUNARIS_2, SERVER_MULTI_HINDI)
            entryValues = arrayOf(SERVER_LUNARIS_1, SERVER_LUNARIS_2, SERVER_MULTI_HINDI)
            setDefaultValue(emptySet<String>())
            summary = "Hide selected servers from the hoster list"
        }.let(screen::addPreference)

        MultiSelectListPreference(screen.context).apply {
            key = PREF_EXCLUDED_AUDIO_KEY
            title = "Excluded audio"
            entries = EXCLUDED_AUDIO_ENTRIES
            entryValues = EXCLUDED_AUDIO_VALUES
            setDefaultValue(emptySet<String>())
            summary = "Hide selected audio languages from quality sheets"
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
        val type: String? = null,
        val title: AniListTitle = AniListTitle(),
        val coverImage: AniListCover? = null,
        val description: String? = null,
        val genres: List<String> = emptyList(),
        val status: String? = null,
        val format: String? = null,
        val episodes: Int? = null,
        val duration: Int? = null,
        val averageScore: Int? = null,
        val season: String? = null,
        val seasonYear: Int? = null,
        val source: String? = null,
        val studios: AniListStudios? = null,
        val nextAiringEpisode: AniListNextAiring? = null,
        val relations: AniListRelations? = null,
        val recommendations: AniListRecommendations? = null,
    )

    @Serializable
    private data class AniListStudios(
        val nodes: List<AniListStudioNode> = emptyList(),
    )

    @Serializable
    private data class AniListStudioNode(
        val name: String? = null,
    )

    @Serializable
    private data class AniListRelations(
        val edges: List<AniListRelationEdge> = emptyList(),
    )

    @Serializable
    private data class AniListRelationEdge(
        val relationType: String? = null,
        val node: AniListMedia? = null,
    )

    @Serializable
    private data class AniListRecommendations(
        val nodes: List<AniListRecommendationNode> = emptyList(),
    )

    @Serializable
    private data class AniListRecommendationNode(
        val mediaRecommendation: AniListMedia? = null,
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

    @Serializable
    private data class MultiSearchResponse(
        val items: List<MultiSearchItem> = emptyList(),
    )

    @Serializable
    private data class MultiSearchItem(
        val title: String? = null,
        val slug: String? = null,
        val type: String? = null,
    )

    @Serializable
    private data class MultiSeriesResponse(
        val episodes: List<MultiEpisodeItem> = emptyList(),
    )

    @Serializable
    private data class MultiEpisodeItem(
        val episodeNumber: Int? = null,
        val slug: String? = null,
        val extractUrl: String? = null,
    )

    @Serializable
    private data class MultiExtractResponse(
        val defaultAudioOrder: List<String> = emptyList(),
        val servers: List<MultiServerItem> = emptyList(),
    )

    @Serializable
    private data class MultiServerItem(
        val name: String? = null,
        val referer: String? = null,
        val m3u8Url: String? = null,
        val proxiedM3u8Url: String? = null,
    )

    companion object {
        private const val ANILIST_GRAPHQL = "https://graphql.anilist.co"
        private const val ANIZIP_API = "https://api.ani.zip/mappings?anilist_id="
        private const val MULTI_API = "https://multiapi.zanora.xyz"
        private const val MULTI_EMBED = "https://multi.zanora.xyz"

        private const val SERVER_LUNARIS_1 = "Lunaris P1"
        private const val SERVER_LUNARIS_2 = "Lunaris P2"
        private const val SERVER_MULTI_HINDI = "Multi"

        private const val PER_PAGE = 24
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val DEFAULT_UA = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

        private val WATCH_PATH_REGEX = Regex("""/anime/(\d+)/watch/(\d+)""")
        private val M3U8_REGEX = Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""")
        private val VTT_REGEX = Regex("""https?://[^\s"'<>\\]+\.vtt[^\s"'<>\\]*""")
        private val HTML_TAG_REGEX = Regex("<[^>]+>")
        private val NON_ALNUM_REGEX = Regex("[^a-z0-9]")
        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")
        private val HLS_AUDIO_REGEX = Regex("""#EXT-X-MEDIA:TYPE=AUDIO,([^\r\n]+)""")
        private val HLS_URI_ATTR = Regex("""URI="([^"]+)"""")
        private val HLS_NAME_ATTR = Regex("""NAME="([^"]+)"""")
        private val HLS_LANG_ATTR = Regex("""LANGUAGE="([^"]+)"""")

        private const val PREF_QUALITY_KEY = "pref_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private const val PREF_SERVER_KEY = "pref_server"
        private const val PREF_SERVER_DEFAULT = SERVER_LUNARIS_1
        private const val PREF_AUDIO_KEY = "pref_audio"
        private const val PREF_AUDIO_DEFAULT = "japanese"
        private const val PREF_EXCLUDED_SERVERS_KEY = "pref_excluded_servers"
        private const val PREF_EXCLUDED_AUDIO_KEY = "pref_excluded_audio"

        private val AUDIO_ENTRIES = arrayOf("Japanese", "English", "Hindi", "Tamil", "Telugu", "Bengali", "Malayalam", "Kannada")
        private val AUDIO_VALUES = arrayOf("japanese", "english", "hindi", "tamil", "telugu", "bengali", "malayalam", "kannada")
        private val EXCLUDED_AUDIO_ENTRIES = AUDIO_ENTRIES
        private val EXCLUDED_AUDIO_VALUES = AUDIO_VALUES

        private val GENRE_OPTIONS = listOf(
            "All Genres" to "",
            "Action" to "Action",
            "Adventure" to "Adventure",
            "Comedy" to "Comedy",
            "Drama" to "Drama",
            "Ecchi" to "Ecchi",
            "Fantasy" to "Fantasy",
            "Horror" to "Horror",
            "Mahou Shoujo" to "Mahou Shoujo",
            "Mecha" to "Mecha",
            "Music" to "Music",
            "Mystery" to "Mystery",
            "Psychological" to "Psychological",
            "Romance" to "Romance",
            "Sci-Fi" to "Sci-Fi",
            "Slice of Life" to "Slice of Life",
            "Sports" to "Sports",
            "Supernatural" to "Supernatural",
            "Thriller" to "Thriller",
        )

        private val FORMAT_OPTIONS = listOf(
            "All Formats" to "",
            "TV" to "TV",
            "TV Short" to "TV_SHORT",
            "Movie" to "MOVIE",
            "Special" to "SPECIAL",
            "OVA" to "OVA",
            "ONA" to "ONA",
            "Music" to "MUSIC",
        )

        private val STATUS_OPTIONS = listOf(
            "All Statuses" to "",
            "Releasing" to "RELEASING",
            "Finished" to "FINISHED",
            "Not Yet Released" to "NOT_YET_RELEASED",
            "Cancelled" to "CANCELLED",
            "Hiatus" to "HIATUS",
        )

        private val SEASON_OPTIONS = listOf(
            "All Seasons" to "",
            "Winter" to "WINTER",
            "Spring" to "SPRING",
            "Summer" to "SUMMER",
            "Fall" to "FALL",
        )

        private val SORT_OPTIONS = listOf(
            "Trending" to "TRENDING_DESC",
            "Popular" to "POPULARITY_DESC",
            "Latest" to "UPDATED_AT_DESC",
            "Score" to "SCORE_DESC",
            "Favorites" to "FAVOURITES_DESC",
        )

        private const val LISTING_QUERY = """
            query (
              ${'$'}page: Int,
              ${'$'}perPage: Int,
              ${'$'}sort: [MediaSort],
              ${'$'}search: String,
              ${'$'}genre: String,
              ${'$'}format: MediaFormat,
              ${'$'}status: MediaStatus,
              ${'$'}season: MediaSeason,
              ${'$'}seasonYear: Int
            ) {
              Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                pageInfo { hasNextPage }
                media(
                  type: ANIME,
                  sort: ${'$'}sort,
                  search: ${'$'}search,
                  genre: ${'$'}genre,
                  format: ${'$'}format,
                  status: ${'$'}status,
                  season: ${'$'}season,
                  seasonYear: ${'$'}seasonYear,
                  isAdult: false
                ) {
                  id
                  title { romaji english native }
                  coverImage { extraLarge large }
                  genres
                  status
                  format
                  description
                  episodes
                  duration
                  averageScore
                  season
                  seasonYear
                  source
                  studios(isMain: true) { nodes { name } }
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
                format
                description
                episodes
                duration
                averageScore
                season
                seasonYear
                source
                studios(isMain: true) { nodes { name } }
                nextAiringEpisode { episode }
              }
            }
        """

        private const val RELATED_QUERY = """
            query (${'$'}id: Int) {
              Media(id: ${'$'}id, type: ANIME) {
                relations {
                  edges {
                    relationType
                    node {
                      id
                      type
                      title { romaji english native }
                      coverImage { extraLarge large }
                      status
                    }
                  }
                }
                recommendations(perPage: 12, sort: RATING_DESC) {
                  nodes {
                    mediaRecommendation {
                      id
                      type
                      title { romaji english native }
                      coverImage { extraLarge large }
                      status
                    }
                  }
                }
              }
            }
        """
    }
}
