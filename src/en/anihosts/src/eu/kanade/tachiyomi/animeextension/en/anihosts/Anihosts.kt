package eu.kanade.tachiyomi.animeextension.en.anihosts

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parallelCatchingFlatMap
import keiyoushi.utils.parseAs
import keiyoushi.utils.toJsonString
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.text.DecimalFormat
import java.util.Locale

@Source
abstract class Anihosts :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences: SharedPreferences by getPreferencesLazy()

    private val flixStreamInterceptor = FlixStreamInterceptor { headers }

    override val streamInterceptors: List<StreamInterceptor> = listOf(flixStreamInterceptor)

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    private val kazeExtractor by lazy { KazeExtractor(client, playlistUtils, headers, baseUrl, flixStreamInterceptor) }

    private val megaPlayExtractor by lazy { MegaPlayExtractor(client, playlistUtils, baseUrl) }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(4) { it.host == baseUrl.toHttpUrl().host }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Referer", "$baseUrl/")
        .set("Origin", baseUrl)

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = fetchFeed(page = page, sort = "POPULARITY_DESC")

    // =============================== Latest ===============================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = fetchFeed(page = page, sort = "UPDATED_AT_DESC")

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val sort = filters.firstInstanceOrNull<SortFilter>()?.toUriPart()
        val format = filters.firstInstanceOrNull<FormatFilter>()?.toUriPart()
        val status = filters.firstInstanceOrNull<StatusFilter>()?.toUriPart()
        val genre = filters.firstInstanceOrNull<GenreFilter>()?.toUriPart()
        return fetchFeed(
            page = page,
            sort = sort?.takeIf { it.isNotEmpty() },
            format = format?.takeIf { it.isNotEmpty() },
            status = status?.takeIf { it.isNotEmpty() },
            genre = genre?.takeIf { it.isNotEmpty() },
            search = query.trim().takeIf { it.isNotEmpty() },
        )
    }

    private suspend fun fetchFeed(
        page: Int,
        sort: String? = null,
        format: String? = null,
        status: String? = null,
        genre: String? = null,
        search: String? = null,
    ): AnimesPage {
        val url = "$baseUrl/api/feed".toHttpUrl().newBuilder().apply {
            addQueryParameter("type", "category")
            addQueryParameter("page", page.toString())
            addQueryParameter("perPage", "24")
            sort?.let { addQueryParameter("sort", it) }
            format?.let { addQueryParameter("format", it) }
            status?.let { addQueryParameter("status", it) }
            genre?.let { addQueryParameter("genre", it) }
            search?.let { addQueryParameter("search", it) }
        }.build()

        val dto = client.get(url).parseAs<FeedResponseDto>()
        val items = dto.items.mapNotNull { item ->
            val slug = item.slug?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val itemTitle = item.title?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            SAnime.create().apply {
                this.url = "/anime/$slug"
                title = itemTitle
                thumbnail_url = item.poster ?: item.image ?: item.bannerImage ?: item.banner
            }
        }
        return AnimesPage(items, dto.pageInfo?.hasNextPage == true)
    }

    override fun getFilterList() = getFilters()

    // =========================== Anime Details ============================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        val slug = anime.url.substringAfter("/anime/").substringBefore("?").substringBefore("/")
        val baseSeasonUrl = "$baseUrl/api/season".toHttpUrl().newBuilder()
            .addQueryParameter("slug", slug)
            .build()
        val data = client.get(baseSeasonUrl).parseAs<SeasonResponseDto>()
        val info = data.info

        val updatedAnime = if (fetchDetails && info != null) {
            SAnime.create().apply {
                url = anime.url
                title = info.title ?: anime.title
                thumbnail_url = info.image ?: anime.thumbnail_url
                genre = info.genres.takeIf { it.isNotEmpty() }?.joinToString(", ")
                status = parseStatus(info.status)
                description = buildString {
                    val syn = info.synopsis ?: info.description
                    if (!syn.isNullOrBlank()) appendLine(syn.trim())
                    val details = buildList {
                        info.japaneseTitle?.takeIf { it.isNotBlank() }?.let { add("Japanese: $it") }
                        info.type?.takeIf { it.isNotBlank() }?.let { add("Type: $it") }
                        info.score?.let { add("Score: ${String.format(Locale.US, "%.1f", it)}") }
                        info.premiered?.takeIf { it.isNotBlank() }?.let { add("Premiered: $it") }
                            ?: info.year?.let { add("Year: $it") }
                        info.totalEpisodes?.let { add("Episodes: $it") }
                    }
                    if (details.isNotEmpty()) {
                        if (isNotEmpty()) appendLine()
                        append(details.joinToString("\n"))
                    }
                }.trim()
            }
        } else {
            null
        }

        val updatedEpisodes = if (fetchEpisodes) {
            val seasons = info?.seasons.orEmpty()
            val multiSeason = seasons.size > 1
            val defaultOwner = info?.malId?.toString() ?: info?.id ?: slug.substringAfterLast("-")
            val epList = mutableListOf<SEpisode>()
            val numFormat = DecimalFormat("0.#")

            if (multiSeason) {
                for (season in seasons) {
                    val seasonId = season.id ?: continue
                    val seasonData = if (seasonId == (data.activeSeason ?: 1)) {
                        data
                    } else {
                        runCatching {
                            val sUrl = "$baseUrl/api/season".toHttpUrl().newBuilder()
                                .addQueryParameter("slug", slug)
                                .addQueryParameter("season", seasonId.toString())
                                .build()
                            client.get(sUrl).parseAs<SeasonResponseDto>()
                        }.getOrNull() ?: continue
                    }
                    val seasonLabel = season.season ?: season.title ?: "Season $seasonId"
                    seasonData.episodes.forEach { ep ->
                        epList += ep.toSEpisode(defaultOwner, seasonId, seasonLabel, numFormat, true, (epList.size + 1).toFloat())
                    }
                }
            } else {
                data.episodes.forEach { ep ->
                    epList += ep.toSEpisode(defaultOwner, 1, null, numFormat, false, null)
                }
            }

            epList.reversed()
        } else {
            null
        }

        return SAnimeUpdate(updatedAnime ?: anime, updatedEpisodes ?: episodes)
    }

    private fun EpisodeDto.toSEpisode(
        defaultOwner: String,
        seasonId: Int,
        seasonLabel: String?,
        numFormat: DecimalFormat,
        multiSeason: Boolean,
        sequentialNumber: Float?,
    ): SEpisode {
        val parts = ids?.split(":")
        val owner = parts?.getOrNull(0)?.takeIf { it.isNotBlank() } ?: defaultOwner
        val epSlug = slug?.takeIf { it.isNotBlank() }
            ?: parts?.getOrNull(1)?.takeIf { it.isNotBlank() }
            ?: number?.let { numFormat.format(it) }
            ?: "1"
        val epNumFloat = number?.toFloat() ?: epSlug.toFloatOrNull() ?: 0f
        val epNumText = number?.let { numFormat.format(it) } ?: epSlug

        return SEpisode.create().apply {
            url = "/p/$owner/$epSlug"
            episode_number = sequentialNumber ?: epNumFloat
            name = buildString {
                if (multiSeason) append("S$seasonId ")
                append("Ep. $epNumText")
                title?.takeIf { it.isNotBlank() }?.let { append(" - $it") }
            }
            preview_url = thumbnail
            if (multiSeason && !seasonLabel.isNullOrBlank()) {
                scanlator = seasonLabel
            }
        }
    }

    private fun parseStatus(status: String?): Int = when (status?.uppercase(Locale.ROOT)) {
        "RELEASING" -> SAnime.ONGOING
        "FINISHED" -> SAnime.COMPLETED
        "CANCELLED" -> SAnime.CANCELLED
        "NOT_YET_RELEASED" -> SAnime.LICENSED
        else -> SAnime.UNKNOWN
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val path = episode.url.substringAfter("/p/").substringBefore("?")
        val owner = path.substringBefore("/")
        val ep = path.substringAfter("/")
        if (owner.isBlank() || ep.isBlank()) return emptyList()

        val excludedAudio = preferences.getStringSet(PREF_EXCLUDED_AUDIO_KEY, emptySet()).orEmpty()
        val excludedServers = preferences.getStringSet(PREF_EXCLUDED_SERVERS_KEY, emptySet()).orEmpty()
        val audioCandidates = listOf(
            "sub" to "Japanese",
            "dub" to "English",
        ).filter { (_, label) -> label !in excludedAudio }

        val hosters = mutableListOf<Hoster>()

        if ("Kaze" !in excludedServers && "Japanese" !in excludedAudio) {
            val kazeRef = listOf(
                StreamRefDto(
                    owner = owner,
                    episode = ep,
                    audioKind = "sub",
                    audioLabel = "Japanese",
                    streamUrl = "$baseUrl/p/home/embed/mal/$owner/$ep",
                ),
            )
            hosters += Hoster(hosterName = "Kaze", internalData = kazeRef.toJsonString())
        }

        if ("Megaplay" !in excludedServers) {
            val megaRefs = audioCandidates.map { (kind, label) ->
                StreamRefDto(
                    owner = owner,
                    episode = ep,
                    audioKind = kind,
                    audioLabel = label,
                    streamUrl = "${MegaPlayExtractor.MEGAPLAY}/stream/mal/$owner/$ep/$kind",
                )
            }
            if (megaRefs.isNotEmpty()) {
                hosters += Hoster(hosterName = "Megaplay", internalData = megaRefs.toJsonString())
            }
        }

        if ("Edge" !in excludedServers) {
            val playerHeaders = headers.newBuilder()
                .set("Referer", "$baseUrl/p/$owner/$ep")
                .set("Origin", baseUrl)
                .build()
            val edgeRefs = audioCandidates.mapNotNull { (kind, label) ->
                val streamUrl = "$EDGE_HOST/v/$owner/$ep/$kind.m3u8"
                if (isPlaylistReachable(streamUrl, playerHeaders)) {
                    StreamRefDto(
                        owner = owner,
                        episode = ep,
                        audioKind = kind,
                        audioLabel = label,
                        streamUrl = streamUrl,
                    )
                } else {
                    null
                }
            }
            if (edgeRefs.isNotEmpty()) {
                hosters += Hoster(hosterName = "Edge", internalData = edgeRefs.toJsonString())
            }
        }

        return hosters
    }

    override fun List<Hoster>.sortHosters(): List<Hoster> {
        val preferred = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT
        return sortedByDescending { it.hosterName.equals(preferred, ignoreCase = true) }
    }

    private fun isPlaylistReachable(url: String, reqHeaders: Headers): Boolean = runCatching {
        val req = Request.Builder().url(url).head().headers(reqHeaders).build()
        client.newCall(req).execute().use { it.isSuccessful }
    }.getOrDefault(false)

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val refs = hoster.internalData.parseAs<List<StreamRefDto>>()
        if (refs.isEmpty()) return emptyList()

        if (hoster.hosterName == "Kaze") {
            return refs.parallelCatchingFlatMap { ref ->
                kazeExtractor.videosFromKazePage(ref.streamUrl, ref.audioLabel)
            }.distinctBy { "${it.videoTitle}|${it.videoUrl}" }.sortVideos()
        }

        if (hoster.hosterName == "Megaplay") {
            return refs.parallelCatchingFlatMap { ref ->
                megaPlayExtractor.videosFromEmbed(ref.streamUrl, ref.audioLabel)
            }.distinctBy { "${it.videoTitle}|${it.videoUrl}" }.sortVideos()
        }

        val first = refs.first()
        val subMeta = runCatching {
            val metaUrl = "$CDN_HOST/${first.owner}/${first.episode}"
            client.get(metaUrl).parseAs<SubtitleMetaDto>()
        }.getOrNull()

        val subtitles = subMeta?.tracks.orEmpty()
            .filter { it.role.equals("full", ignoreCase = true) || it.role == null }
            .mapNotNull { track ->
                val rawUrl = track.url ?: track.files?.ass ?: track.files?.vtt ?: track.files?.srt
                    ?: return@mapNotNull null
                val subUrl = runCatching {
                    val path = rawUrl.toHttpUrl().encodedPath
                    "$CDN_HOST$path"
                }.getOrDefault(rawUrl)
                val label = track.label?.takeIf { it.isNotBlank() } ?: track.language ?: "Subtitle"
                Track(subUrl, label)
            }

        val timestamps = buildList {
            subMeta?.chapters?.intro?.let { c ->
                val s = c.start
                val e = c.end
                if (s != null && e != null && e > s) {
                    add(TimeStamp(s, e, c.title ?: "Opening", ChapterType.Opening))
                }
            }
            subMeta?.chapters?.outro?.let { c ->
                val s = c.start
                val e = c.end
                if (s != null && e != null && e > s) {
                    add(TimeStamp(s, e, c.title ?: "Ending", ChapterType.Ending))
                }
            }
        }

        val videos = refs.parallelCatchingFlatMap { ref ->
            val refHeaders = headers.newBuilder()
                .set("Referer", "$baseUrl/p/${ref.owner}/${ref.episode}")
                .set("Origin", baseUrl)
                .build()
            val trackList = if (ref.audioKind == "sub") subtitles else emptyList()
            val audioTrack = listOf(Track(ref.streamUrl, ref.audioLabel))

            playlistUtils.extractFromHls(
                playlistUrl = ref.streamUrl,
                referer = "$baseUrl/p/${ref.owner}/${ref.episode}",
                masterHeadersGen = { _, _ -> refHeaders },
                videoHeadersGen = { _, _, _ -> refHeaders },
                videoNameGen = { quality -> "${ref.audioLabel} - $quality" },
                subtitleList = trackList,
            ).map { video ->
                video.copy(
                    audioTracks = audioTrack,
                    timestamps = timestamps,
                )
            }.ifEmpty {
                listOf(
                    Video(
                        videoUrl = ref.streamUrl,
                        videoTitle = "${ref.audioLabel} - Auto",
                        headers = refHeaders,
                        subtitleTracks = trackList,
                        audioTracks = audioTrack,
                        timestamps = timestamps,
                    ),
                )
            }
        }

        return videos.distinctBy { "${it.videoTitle}|${it.videoUrl}" }.sortVideos()
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val preferredAudio = preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT) ?: PREF_AUDIO_DEFAULT
        val preferredQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        val targetQ = QUALITY_REGEX.find(preferredQuality)?.groupValues?.get(1)?.toIntOrNull() ?: 1080

        fun audioRank(label: String): Int = when {
            label.equals(preferredAudio, ignoreCase = true) -> 0
            label.equals("Japanese", ignoreCase = true) -> 1
            label.equals("English", ignoreCase = true) -> 2
            else -> 3
        }

        fun qualityValue(title: String): Int = QUALITY_REGEX.find(title)?.groupValues?.get(1)?.toIntOrNull() ?: 0

        return sortedWith(
            compareBy<Video> { audioRank(it.audioTracks.firstOrNull()?.lang ?: it.videoTitle.substringBefore(" - ")) }
                .thenByDescending { qualityValue(it.videoTitle) == targetQ }
                .thenByDescending { qualityValue(it.videoTitle) },
        )
    }

    // ============================== Settings ==============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            entries = QUALITIES,
            entryValues = QUALITIES,
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_AUDIO_KEY,
            title = "Preferred audio",
            entries = AUDIO_OPTIONS,
            entryValues = AUDIO_OPTIONS,
            default = PREF_AUDIO_DEFAULT,
            summary = "%s",
        )
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred server",
            entries = SERVER_OPTIONS,
            entryValues = SERVER_OPTIONS,
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
        )
        screen.addSetPreference(
            key = PREF_EXCLUDED_SERVERS_KEY,
            title = "Excluded servers",
            entries = SERVER_OPTIONS,
            entryValues = SERVER_OPTIONS,
            default = emptySet(),
            summary = "Hide selected servers from the list",
        )
        screen.addSetPreference(
            key = PREF_EXCLUDED_AUDIO_KEY,
            title = "Excluded audio",
            entries = AUDIO_OPTIONS,
            entryValues = AUDIO_OPTIONS,
            default = emptySet(),
            summary = "Hide selected audio languages from the player",
        )
    }

    companion object {
        private const val EDGE_HOST = "https://edge.anihosts.xyz"
        private const val CDN_HOST = "https://cdn.anihosts.xyz"

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Kaze"
        private val SERVER_OPTIONS = listOf("Kaze", "Megaplay", "Edge")
        private const val PREF_EXCLUDED_SERVERS_KEY = "excluded_servers"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"
        private val QUALITIES = listOf("1080p", "720p", "480p", "360p", "Auto")

        private const val PREF_AUDIO_KEY = "preferred_audio"
        private const val PREF_AUDIO_DEFAULT = "Japanese"
        private val AUDIO_OPTIONS = listOf("Japanese", "English")

        private const val PREF_EXCLUDED_AUDIO_KEY = "excluded_audio"

        private val QUALITY_REGEX = Regex("""(\d{3,4})p""")
    }
}
