package eu.kanade.tachiyomi.animeextension.en.anikage

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.m3u8server.M3u8ServerManager
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.FetchType
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.lib.universalextractor.UniversalExtractor
import eu.kanade.tachiyomi.network.GET
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.source.model.VideoThumbnails
import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import uy.kohesive.injekt.injectLazy
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.seconds

@Source
abstract class Anikage :
    AniSource(),
    ConfigurableAnimeSource {

    private val apiUrl get() = "$baseUrl/api/media"

    override val supportsLatest = true

    override val hasRelatedAnime = true
    override val relatedAnimeBySearch = true

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    private val flixStreamInterceptor by lazy { FlixStreamInterceptor({ network.client }) { headers } }

    override val streamInterceptors: List<StreamInterceptor> by lazy { listOf(flixStreamInterceptor) }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder =
        rateLimit(permits = 2, period = 1.seconds) { it.host == baseUrl.toHttpUrl().host }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("Referer", "$baseUrl/")

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }

    private val m3u8Server by lazy { M3u8ServerManager(client) }

    private val universalExtractor by lazy { UniversalExtractor(client) }

    private var cachedProxyUrl: String? = null

    private fun getProxyUrl(): String {
        cachedProxyUrl?.let { return it }
        val found = runCatching {
            val html = client.newCall(GET(baseUrl, headers)).execute().body.string()
            PROXY_URL_REGEX.find(html)?.groupValues?.get(1)?.trimEnd('/')
        }.getOrNull()
        val url = found?.takeIf { it.isNotBlank() } ?: DEFAULT_PROXY_URL
        cachedProxyUrl = url
        return url
    }

    // ============================== Popular ===============================

    override suspend fun getPopularAnime(page: Int): AnimesPage = browse(page, sort = "popularity")

    // ============================== Latest ================================

    override suspend fun getLatestUpdates(page: Int): AnimesPage = browse(page, sort = "updated")

    // =============================== Search ===============================

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        val sort = filters.filterIsInstance<Filters.SortFilter>().firstOrNull()?.toUriPart()
            ?.takeIf { it.isNotEmpty() } ?: if (query.isBlank()) "popularity" else "score"
        val format = filters.filterIsInstance<Filters.FormatFilter>().firstOrNull()?.toUriPart().orEmpty()
        val status = filters.filterIsInstance<Filters.StatusFilter>().firstOrNull()?.toUriPart().orEmpty()
        val season = filters.filterIsInstance<Filters.SeasonFilter>().firstOrNull()?.toUriPart().orEmpty()
        val year = filters.filterIsInstance<Filters.YearFilter>().firstOrNull()?.state?.trim().orEmpty()
        val genres = filters.filterIsInstance<Filters.GenreFilter>().firstOrNull()?.getIncluded().orEmpty()

        return browse(
            page = page,
            sort = sort,
            query = query,
            format = format,
            status = status,
            season = season,
            year = year,
            genres = genres,
        )
    }

    override fun getFilterList(): AnimeFilterList = Filters.build()

    private suspend fun browse(
        page: Int,
        sort: String,
        query: String = "",
        format: String = "",
        status: String = "",
        season: String = "",
        year: String = "",
        genres: List<String> = emptyList(),
    ): AnimesPage {
        val showAdult = preferences.getBoolean(PREF_ADULT_KEY, false)
        val url = "$apiUrl/anime/browse".toHttpUrl().newBuilder().apply {
            if (query.isNotBlank()) addQueryParameter("q", query)
            addQueryParameter("sort", sort)
            addQueryParameter("page", page.toString())
            addQueryParameter("limit", "25")
            addQueryParameter("adult", showAdult.toString())
            if (format.isNotEmpty()) addQueryParameter("format", format)
            if (status.isNotEmpty()) addQueryParameter("status", status)
            if (season.isNotEmpty()) addQueryParameter("season", season)
            if (year.isNotEmpty()) {
                addQueryParameter("yearMin", year)
                addQueryParameter("yearMax", year)
            }
            if (genres.isNotEmpty()) addQueryParameter("genres", genres.joinToString(","))
        }.build()

        val response = client.newCall(GET(url, headers)).execute()
        val dto = response.parseAs<BrowseResponseDto>()
        val animes = dto.data.map { it.toSAnime() }
        return AnimesPage(animes, dto.hasNext)
    }

    // ===================== Anime Details & Episodes =======================

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = coroutineScope {
        val slug = extractSlug(anime.url)
        val detailsDeferred = if (fetchDetails) {
            async {
                val dto = client.get("$apiUrl/anime/$slug", headers).parseAs<DetailsResponseDto>()
                (dto.anime ?: AnimeItemDto(slug = slug)).toSAnime()
            }
        } else {
            null
        }
        val episodesDeferred = if (fetchEpisodes) {
            async {
                client.get("$apiUrl/anime/$slug/episodes", headers)
                    .parseAs<List<EpisodeDto>>()
                    .map { it.toSEpisode(slug) }
                    .sortedByDescending { it.episode_number }
            }
        } else {
            null
        }

        SAnimeUpdate(
            anime = detailsDeferred?.await() ?: anime,
            episodes = episodesDeferred?.await() ?: episodes,
        )
    }

    // =========================== Related Anime ============================

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> {
        val slug = extractSlug(anime.url)
        val dto = client.get("$apiUrl/anime/$slug", headers).parseAs<DetailsResponseDto>()
        val currentSlug = dto.anime?.slug
        val seen = mutableSetOf<String>()
        if (!currentSlug.isNullOrBlank()) seen.add(currentSlug)

        val items = dto.anime?.relations.orEmpty().mapNotNull { rel ->
            val relSlug = rel.slug?.takeIf { it.isNotBlank() && seen.add(it) } ?: return@mapNotNull null
            val relTitle = rel.title?.best()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            SAnime.create().apply {
                title = relTitle
                url = relSlug
                thumbnail_url = rel.coverImage ?: rel.bannerImage
                fetch_type = FetchType.Episodes
            }
        }
        return if (items.isNotEmpty()) listOf(Related("Related", items)) else emptyList()
    }

    // ============================ Video Links =============================

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val (slug, epNum) = parseEpisodeUrl(episode.url)

        val serverData = client.newCall(
            GET("$apiUrl/anime/$slug/episodes/$epNum/servers", headers),
        ).execute().parseAs<ServersResponseDto>()

        val preferredServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT
        val excludedServers = preferences.getStringSet(PREF_EXCLUDE_SERVERS_KEY, emptySet()) ?: emptySet()
        val excludedLower = excludedServers.map { it.lowercase() }.toSet()

        val filteredServers = serverData.servers.filter { server ->
            val id = server.id ?: return@filter false
            val name = id.replaceFirstChar { it.uppercase() }
            id.lowercase() !in excludedLower && name.lowercase() !in excludedLower
        }.ifEmpty { serverData.servers }

        return filteredServers.mapNotNull { server ->
            val serverId = server.id ?: return@mapNotNull null
            Hoster(
                hosterName = serverId.replaceFirstChar { it.uppercase() },
                hosterUrl = json.encodeToString(
                    HosterData(
                        slug = slug,
                        epNum = epNum,
                        serverId = serverId,
                        subTypes = server.subTypes,
                    ),
                ),
            )
        }.sortedWith(
            compareByDescending { it.hosterName.equals(preferredServer, ignoreCase = true) },
        )
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val excludedServers = preferences.getStringSet(PREF_EXCLUDE_SERVERS_KEY, emptySet()) ?: emptySet()
        if (hoster.hosterName.lowercase() in excludedServers.map { it.lowercase() }) {
            return emptyList()
        }

        val hosterData = runCatching { hoster.hosterUrl.parseAs<HosterData>(json) }.getOrNull()
        if (hosterData != null) {
            return resolveHosterVideos(hoster.hosterName, hosterData).sortVideos()
        }
        val entries = runCatching { hoster.hosterUrl.parseAs<List<StreamEntry>>(json) }.getOrNull()
        if (entries != null) {
            return entries
                .flatMap { entry -> runCatching { resolveEntry(hoster.hosterName, entry) }.getOrDefault(emptyList()) }
                .distinctBy { it.videoUrl }
                .sortVideos()
        }
        return emptyList()
    }

    private suspend fun resolveHosterVideos(providerLabel: String, hosterData: HosterData): List<Video> {
        val proxyBase = getProxyUrl()
        val subTypes = hosterData.subTypes.ifEmpty { listOf("sub", "dub") }

        val entries = subTypes.flatMap { lang ->
            val url = "$apiUrl/anime/${hosterData.slug}/episodes/${hosterData.epNum}/sources" +
                "?provider=${hosterData.serverId}&lang=$lang&server=${hosterData.serverId}"
            val dto = fetchSourcesWithBackoff(url) ?: return@flatMap emptyList()
            dto.toStreamEntries(lang, proxyBase)
        }

        return entries
            .flatMap { entry -> runCatching { resolveEntry(providerLabel, entry) }.getOrDefault(emptyList()) }
            .distinctBy { it.videoUrl }
    }

    private suspend fun fetchSourcesWithBackoff(url: String): SourcesResponseDto? {
        val maxRetries = 2
        for (attempt in 0..maxRetries) {
            val response = runCatching {
                client.newCall(GET(url, headers)).execute()
            }.getOrNull() ?: return null

            if (response.code == 429 && attempt < maxRetries) {
                val retryAfter = response.header("Retry-After")?.toLongOrNull()
                response.close()
                val delaySeconds = (retryAfter ?: ((attempt + 1) * 2L)).coerceIn(1L, 10L)
                delay(delaySeconds * 1000L)
                continue
            }

            return response.use { resp ->
                if (!resp.isSuccessful) return@use null
                runCatching { resp.parseAs<SourcesResponseDto>() }.getOrNull()
            }
        }
        return null
    }

    private suspend fun resolveEntry(providerLabel: String, entry: StreamEntry): List<Video> {
        val prefix = listOf(providerLabel, entry.lang, entry.label)
            .filter { it.isNotBlank() }
            .joinToString(" - ")
        val tracks = entry.subtitles.map { Track(it.url, it.label) }
        val referer = entry.referer.ifBlank { "$baseUrl/" }

        if (entry.url.isNotBlank()) {
            val streamHeaders = refererHeaders(referer)

            // `megg` hands out a progressive MP4 instead of a playlist.
            if (!entry.isM3U8) {
                return listOf(
                    Video(
                        videoUrl = entry.url,
                        videoTitle = prefix,
                        headers = streamHeaders,
                        subtitleTracks = tracks,
                    ).withThumbnails(entry.thumbnailTrackUrl, referer),
                )
            }

            // HLS stream (direct from proxy or origin)
            val videos = runCatching {
                playlistUtils.extractFromHls(
                    playlistUrl = entry.url,
                    referer = referer,
                    masterHeaders = streamHeaders,
                    videoHeaders = streamHeaders,
                    subtitleList = tracks,
                    videoNameGen = { quality -> "$prefix - $quality" },
                )
            }.getOrDefault(emptyList())

            if (videos.isNotEmpty()) {
                val resolved = if (entry.url.needsLocalProxy()) videos.viaLocalProxy(referer) else videos
                return resolved.map { it.withThumbnails(entry.thumbnailTrackUrl, referer) }
            }
        }

        // Safety net for embed pages
        return when {
            entry.embedUrl.isEmpty() -> emptyList()

            "megaplay.buzz" in entry.embedUrl || "vidtube.site" in entry.embedUrl ->
                megaPlayVideos(prefix, entry.embedUrl)

            "flixcloud" in entry.embedUrl ->
                extractFlixCloud(prefix, entry)

            "rabbit" in entry.embedUrl || "megacloud" in entry.embedUrl ->
                runCatching { universalExtractor.videosFromUrl(entry.embedUrl, headers, prefix = "$prefix - ") }.getOrDefault(emptyList())

            else -> vibePlayerVideos(prefix, entry.embedUrl)
        }
    }

    /**
     * Re-serves already-resolved media playlists through the bundled local HLS proxy.
     *
     * Two hosts cannot be handed to the player directly. `vivibebe.site` keeps its segments
     * on an image CDN that only answers when the Referer is re-issued on every segment
     * request, and `echovideo.to` returns each playlist as `image/jpeg` from an
     * extension-less URL, so the player never recognises it as HLS in the first place. The
     * proxy re-fetches with our headers, strips any fake image header off the segments, and
     * serves both playlist and segments under the content types the player expects.
     *
     * Called with the per-quality playlists [PlaylistUtils] already resolved, so everything
     * below the proxied URL is a segment.
     */
    private fun List<Video>.viaLocalProxy(referer: String): List<Video> {
        if (isEmpty()) return this
        runCatching { if (!m3u8Server.isRunning()) m3u8Server.startServer() }
        if (!m3u8Server.isRunning()) return this

        val userAgent = headers["User-Agent"]
        return map { video ->
            val proxied = runCatching {
                m3u8Server.processM3u8Url(video.videoUrl, referer.takeIf { it.isNotBlank() }, userAgent)
            }.getOrNull() ?: return@map video

            Video(
                videoUrl = proxied,
                videoTitle = video.videoTitle,
                headers = video.headers,
                subtitleTracks = video.subtitleTracks,
                audioTracks = video.audioTracks,
            )
        }
    }

    private fun refererHeaders(referer: String): Headers = headers.newBuilder()
        .apply { if (referer.isBlank()) removeAll("Referer") else set("Referer", referer) }
        .build()

    /**
     * Resolves VibePlayer-style embeds (vivibebe.site, bibiemb.xyz, ...).
     * The player page exposes a plain master playlist in its source:
     * `const src = "https://<host>/public/stream/<id>/master.m3u8"`
     * plus an optional external subtitle passed through the `?sub=` query parameter.
     */
    private suspend fun vibePlayerVideos(label: String, embedUrl: String): List<Video> {
        val embedHost = embedUrl.toHttpUrl().let { "${it.scheme}://${it.host}" }
        val html = client.newCall(GET(embedUrl, refererHeaders("$baseUrl/"))).execute().body.string()

        val masterUrl = VIBE_SRC_REGEX.find(html)?.groupValues?.get(1)
            ?: M3U8_REGEX.find(html)?.groupValues?.get(1)
            ?: return emptyList()

        val subtitles = embedUrl.toHttpUrl().queryParameter("sub")
            ?.takeIf { it.isNotBlank() }
            ?.let { listOf(Track(it, "English")) }
            ?: emptyList()

        val streamHeaders = refererHeaders("$embedHost/")

        return playlistUtils.extractFromHls(
            playlistUrl = masterUrl,
            referer = "$embedHost/",
            masterHeaders = streamHeaders,
            videoHeaders = streamHeaders,
            subtitleList = subtitles,
            videoNameGen = { quality -> "$label - $quality" },
        )
    }

    private fun megaPlayVideos(label: String, embedUrl: String): List<Video> {
        val embedHost = embedUrl.toHttpUrl().let { "${it.scheme}://${it.host}" }
        val html = client.newCall(GET(embedUrl, refererHeaders("$baseUrl/"))).execute().body.string()

        val dataId = DATA_ID_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()

        val apiHeaders = headers.newBuilder()
            .set("Referer", embedUrl)
            .set("X-Requested-With", "XMLHttpRequest")
            .build()
        val sourcesResponse = client.newCall(
            GET("$embedHost/stream/getSources?id=$dataId", apiHeaders),
        ).execute()
        val data = sourcesResponse.parseAs<MegaPlaySourcesDto>()

        val masterUrl = data.sources?.file ?: return emptyList()
        val subtitles = data.tracks
            .filter { it.kind == "captions" && !it.file.isNullOrBlank() }
            .map { Track(it.file!!, it.label ?: "Subtitle") }
        val thumbnailTrackUrl = data.tracks
            .firstOrNull { it.kind == "thumbnails" && !it.file.isNullOrBlank() }
            ?.file
            .orEmpty()

        val streamHeaders = refererHeaders("$embedHost/")

        val videos = runCatching {
            playlistUtils.extractFromHls(
                playlistUrl = masterUrl,
                referer = "$embedHost/",
                masterHeaders = streamHeaders,
                videoHeaders = streamHeaders,
                subtitleList = subtitles,
                videoNameGen = { quality -> "$label - $quality" },
            )
        }.getOrElse {
            listOf(
                Video(
                    videoUrl = masterUrl,
                    videoTitle = "$label - Auto",
                    headers = streamHeaders,
                    subtitleTracks = subtitles,
                ),
            )
        }
        return videos.map { it.withThumbnails(thumbnailTrackUrl, "$embedHost/") }
    }

    private fun extractFlixCloud(prefix: String, entry: StreamEntry): List<Video> {
        val flixHeaders = headers.newBuilder()
            .set("Accept", "*/*")
            .set("Origin", FlixStreamInterceptor.FLIX_CLOUD_URL)
            .set("Referer", "${FlixStreamInterceptor.FLIX_CLOUD_URL}/")
            .build()

        val html = client.newCall(GET(entry.embedUrl, flixHeaders)).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            resp.body.string()
        }

        val rawJs = FLIX_EMBED_DATA_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
        val rawJson = jsObjectToJson(rawJs)
        val rootObj = json.parseToJsonElement(rawJson).jsonObject
        val embedMeta = runCatching {
            json.decodeFromString<FlixcloudEmbedMetaDto>(rawJson)
        }.getOrDefault(FlixcloudEmbedMetaDto())

        val seed = rootObj["obfuscation_seed"]?.jsonPrimitive?.content ?: return emptyList()
        val wPayloadB64 = rootObj["w_payload"]?.jsonPrimitive?.content ?: return emptyList()
        val obfData = rootObj["obfuscated_crypto_data"]?.jsonObject ?: return emptyList()

        // Field mapping (matches Zr() in FlixCloud player JS)
        var e = seed
        repeat(3) { a -> e = sha256Hex("$e$a") }
        var r = e
        repeat(3) { a -> r = sha256Hex("$r$a") }

        val container = obfData["cd_${e.substring(24, 32)}"]?.jsonObject ?: return emptyList()
        val array = container["ad_${e.substring(32, 40)}"]?.jsonArray ?: return emptyList()
        val obj = array.firstOrNull()?.jsonObject?.get("od_${e.substring(40, 48)}")?.jsonObject ?: return emptyList()

        val frag1B64 = obj["kf_${e.substring(8, 16)}"]?.jsonPrimitive?.content ?: return emptyList()
        val ivB64 = obj["ivf_${e.substring(16, 24)}"]?.jsonPrimitive?.content ?: return emptyList()
        val frag2B64 = rootObj["${r.substring(0, 16)}_${r.substring(16, 24)}"]?.jsonPrimitive?.content ?: return emptyList()
        val token = rootObj["${e.substring(48, 64)}_${e.substring(56, 64)}"]?.jsonPrimitive?.content ?: return emptyList()

        val m3u8Json = client.newCall(
            GET("${FlixStreamInterceptor.FLIX_CLOUD_URL}/api/m3u8/$token", flixHeaders),
        ).execute().use { resp ->
            if (!resp.isSuccessful) return emptyList()
            json.parseToJsonElement(resp.body.string()).jsonObject
        }

        val vidB64 = m3u8Json[sha256Hex("${token}vid").substring(0, 10)]?.jsonPrimitive?.content ?: return emptyList()
        val keyB64 = m3u8Json[sha256Hex("${token}key").substring(0, 10)]?.jsonPrimitive?.content ?: return emptyList()

        val frag1 = Base64.decode(frag1B64, Base64.DEFAULT)
        val frag2 = Base64.decode(frag2B64, Base64.DEFAULT)
        val frag3 = Base64.decode(keyB64, Base64.DEFAULT)
        val iv = Base64.decode(ivB64, Base64.DEFAULT)
        val cipherText = Base64.decode(vidB64, Base64.DEFAULT)

        val wasm = FlixWasm.Instance(Base64.decode(wPayloadB64, Base64.DEFAULT))
        val rawKey = wasm.runR(frag1, frag2, frag3, seed.substring(0, 8).toUInt(16).toInt())

        val seedBytes = seed.toByteArray(Charsets.UTF_8)
        val pbkdf = pbkdf2HmacSha256(rawKey, seedBytes, 1000)
        for (i in 0 until 32) {
            pbkdf[i] = (pbkdf[i].toInt() xor seedBytes[i % seedBytes.size].toInt()).toByte()
        }
        val aesKey = MessageDigest.getInstance("SHA-256").digest(pbkdf)

        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(iv))
        val streamUrl = String(cipher.doFinal(cipherText), Charsets.UTF_8).trim()
        if (streamUrl.isBlank()) return emptyList()

        flixStreamInterceptor.registerStream(streamUrl, wasm.playlistKey)

        val entryTracks = entry.subtitles.map { Track(it.url, it.label) }
        val embedTracks = embedMeta.subtitles
            ?.mapNotNull { sub ->
                val subUrl = sub.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                Track(subUrl, sub.language ?: "Unknown")
            }.orEmpty()
        val subtitleTracks = (embedTracks + entryTracks).distinctBy { it.url }

        val timestamps = buildList {
            embedMeta.intro_chapter?.let { c ->
                val s = c.start
                val end = c.end
                if (s != null && end != null && end > s) {
                    add(TimeStamp(s, end, c.title ?: "Opening", ChapterType.Opening))
                }
            }
            embedMeta.outro_chapter?.let { c ->
                val s = c.start
                val end = c.end
                if (s != null && end != null && end > s) {
                    add(TimeStamp(s, end, c.title ?: "Ending", ChapterType.Ending))
                }
            }
        }

        val referer = entry.referer.ifBlank { "$baseUrl/" }
        val videos = runCatching {
            playlistUtils.extractFromHls(
                playlistUrl = streamUrl,
                referer = "${FlixStreamInterceptor.FLIX_CLOUD_URL}/",
                masterHeadersGen = { _, _ -> flixHeaders },
                videoHeadersGen = { _, _, _ -> flixHeaders },
                subtitleList = subtitleTracks,
                videoNameGen = { quality -> "$prefix - $quality" },
            )
        }.getOrDefault(emptyList()).ifEmpty {
            listOf(
                Video(
                    videoUrl = streamUrl,
                    videoTitle = "$prefix - Auto",
                    headers = flixHeaders,
                    subtitleTracks = subtitleTracks,
                ),
            )
        }

        return videos.map { video ->
            video.copy(timestamps = timestamps).withThumbnails(entry.thumbnailTrackUrl, referer)
        }
    }

    private fun pbkdf2HmacSha256(password: ByteArray, salt: ByteArray, iterations: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(password, "HmacSHA256"))
        val saltBlock = ByteArray(salt.size + 4)
        System.arraycopy(salt, 0, saltBlock, 0, salt.size)
        saltBlock[salt.size + 3] = 1
        var u = mac.doFinal(saltBlock)
        val result = u.copyOf()
        for (i in 1 until iterations) {
            u = mac.doFinal(u)
            for (j in result.indices) {
                result[j] = (result[j].toInt() xor u[j].toInt()).toByte()
            }
        }
        return result
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun jsObjectToJson(input: String): String {
        val out = StringBuilder(input.length + 64)
        var i = 0
        val n = input.length
        var expectKeyOrClose = false

        while (i < n) {
            val c = input[i]
            when {
                c == '"' -> {
                    out.append(c)
                    i++
                    while (i < n) {
                        val sc = input[i]
                        out.append(sc)
                        i++
                        if (sc == '\\' && i < n) {
                            out.append(input[i])
                            i++
                        } else if (sc == '"') {
                            break
                        }
                    }
                    expectKeyOrClose = false
                }

                c == '\'' -> {
                    out.append('"')
                    i++
                    while (i < n) {
                        val sc = input[i]
                        if (sc == '\\' && i + 1 < n) {
                            val next = input[i + 1]
                            if (next == '\'') out.append('\'') else out.append(sc).append(next)
                            i += 2
                        } else if (sc == '\'') {
                            i++
                            break
                        } else if (sc == '"') {
                            out.append("\\\"")
                            i++
                        } else {
                            out.append(sc)
                            i++
                        }
                    }
                    out.append('"')
                    expectKeyOrClose = false
                }

                c == '{' || c == ',' -> {
                    out.append(c)
                    i++
                    expectKeyOrClose = true
                }

                c.isWhitespace() -> {
                    out.append(c)
                    i++
                }

                input.startsWith("void 0", i) &&
                    (i == 0 || !input[i - 1].isLetterOrDigit()) &&
                    (i + 6 >= n || !input[i + 6].isLetterOrDigit()) -> {
                    out.append("null")
                    i += 6
                    expectKeyOrClose = false
                }

                expectKeyOrClose && (c.isLetter() || c == '_' || c == '$') -> {
                    val start = i
                    while (i < n && (input[i].isLetterOrDigit() || input[i] == '_' || input[i] == '$')) i++
                    val ident = input.substring(start, i)
                    var j = i
                    while (j < n && input[j].isWhitespace()) j++
                    when {
                        j < n && input[j] == ':' -> out.append('"').append(ident).append('"')
                        ident == "undefined" -> out.append("null")
                        else -> out.append(ident)
                    }
                    expectKeyOrClose = false
                }

                !expectKeyOrClose && input.startsWith("undefined", i) &&
                    (i == 0 || !input[i - 1].isLetterOrDigit()) &&
                    (i + 9 >= n || !input[i + 9].isLetterOrDigit()) -> {
                    out.append("null")
                    i += 9
                }

                else -> {
                    out.append(c)
                    i++
                    expectKeyOrClose = false
                }
            }
        }
        return out.toString()
    }

    // ============================ Seek Previews ===========================

    override suspend fun fetchVideoThumbnails(video: Video): VideoThumbnails? {
        val internal = video.internalData
        if (!internal.startsWith(THUMBNAILS_PREFIX)) return null
        val payload = internal.removePrefix(THUMBNAILS_PREFIX)
        val vttUrlStr = payload.substringBefore('\n')
        val referer = payload.substringAfter('\n', "$baseUrl/")
        val vttUrl = vttUrlStr.toHttpUrlOrNull() ?: return null
        val vttHeaders = refererHeaders(referer)
        return VideoThumbnails.fromVtt(network.client.get(vttUrl, vttHeaders))
    }

    private fun Video.withThumbnails(vttUrl: String, referer: String): Video {
        if (vttUrl.isBlank()) return this
        return Video(
            videoUrl = videoUrl,
            videoTitle = videoTitle,
            resolution = resolution,
            bitrate = bitrate,
            headers = headers,
            preferred = preferred,
            subtitleTracks = subtitleTracks,
            audioTracks = audioTracks,
            timestamps = timestamps,
            mpvArgs = mpvArgs,
            ffmpegStreamArgs = ffmpegStreamArgs,
            ffmpegVideoArgs = ffmpegVideoArgs,
            internalData = "$THUMBNAILS_PREFIX$vttUrl\n$referer",
            initialized = initialized,
        )
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        val type = preferences.getString(PREF_TYPE_KEY, PREF_TYPE_DEFAULT) ?: PREF_TYPE_DEFAULT
        val server = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.contains(server, ignoreCase = true) }
                .thenByDescending { it.videoTitle.contains(type, ignoreCase = true) }
                .thenByDescending { it.videoTitle.contains(quality, ignoreCase = true) }
                .thenByDescending { it.resolution ?: 0 },
        )
    }

    private fun extractSlug(url: String): String = url.substringBefore("#")
        .substringBefore("?")
        .trimEnd('/')
        .substringAfterLast('/')

    private fun parseEpisodeUrl(url: String): Pair<String, String> {
        val slug = extractSlug(url)
        val epNum = when {
            "#ep=" in url -> url.substringAfter("#ep=").substringBefore("&").substringBefore("#")
            "?ep=" in url -> url.substringAfter("?ep=").substringBefore("&").substringBefore("#")
            else -> "1"
        }
        return slug to epNum
    }

    // ============================= Preferences ============================

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred server",
            summary = "%s",
            entries = SERVER_LIST,
            entryValues = SERVER_LIST,
            default = PREF_SERVER_DEFAULT,
        )
        screen.addSetPreference(
            key = PREF_EXCLUDE_SERVERS_KEY,
            title = "Exclude servers",
            summary = "Select servers to exclude from episode streams",
            entries = SERVER_LIST,
            entryValues = SERVER_LIST,
            default = emptySet(),
        )
        screen.addListPreference(
            key = PREF_TYPE_KEY,
            title = "Preferred audio type",
            summary = "%s",
            entries = listOf("Sub", "Dub"),
            entryValues = listOf("SUB", "DUB"),
            default = PREF_TYPE_DEFAULT,
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred quality",
            summary = "%s",
            entries = listOf("1080p", "720p", "360p"),
            entryValues = listOf("1080p", "720p", "360p"),
            default = PREF_QUALITY_DEFAULT,
        )
        screen.addSwitchPreference(
            key = PREF_ADULT_KEY,
            title = "Show adult content",
            summary = "Include 18+ titles in browse and search results.",
            default = false,
        )
    }

    companion object {
        private val DATA_ID_REGEX by lazy { Regex("""data-id=["']?(\d+)""") }

        // VibePlayer-style pages embed the master playlist in plain source.
        private val VIBE_SRC_REGEX by lazy { Regex("""const\s+src\s*=\s*"([^"]+\.m3u8[^"]*)"""") }
        private val M3U8_REGEX by lazy { Regex("""(https?://[^"'\s<>]+\.m3u8[^"'\s<>]*)""") }
        private val FLIX_EMBED_DATA_REGEX by lazy {
            Regex("""type:\s*"data",\s*data:\s*(\{.*?\}),?\s*uses:""", RegexOption.DOT_MATCHES_ALL)
        }

        private const val PREF_SERVER_KEY = "preferred_server"
        private const val PREF_SERVER_DEFAULT = "Koto"

        private const val PREF_EXCLUDE_SERVERS_KEY = "exclude_servers"

        private val SERVER_LIST = listOf("Koto", "Ken", "Wave", "Kite", "Nero", "Megg", "Pam", "Zen")

        private const val PREF_TYPE_KEY = "preferred_type"
        private const val PREF_TYPE_DEFAULT = "SUB"

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_DEFAULT = "1080p"

        private const val PREF_ADULT_KEY = "show_adult"

        private const val DEFAULT_PROXY_URL = "https://og.bakayaro.live"
        private val PROXY_URL_REGEX by lazy { Regex(""""PUBLIC_PROXY_URL"\s*:\s*"([^"]+)"""") }
        private const val THUMBNAILS_PREFIX = "vtt:"
    }
}

// ==============================================================================
// Stream Proxy URL Resolution & Local Proxy Checks
// ==============================================================================

const val DEFAULT_PROXY_URL = "https://og.bakayaro.live"

fun resolveProxyUrl(tokenOrUrl: String?, isM3U8: Boolean = false, proxyBase: String = DEFAULT_PROXY_URL): String {
    if (tokenOrUrl.isNullOrBlank()) return ""
    val trimmed = tokenOrUrl.trim()
    if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed
    val base = proxyBase.trimEnd('/')
    val defaultPath = if (isM3U8) "m3u8" else "stream"
    return when {
        trimmed.startsWith("/stream/") || trimmed.startsWith("/m3u8/") || trimmed.startsWith("/hls/") -> "$base$trimmed"
        trimmed.startsWith("stream/") || trimmed.startsWith("m3u8/") || trimmed.startsWith("hls/") -> "$base/$trimmed"
        else -> "$base/$defaultPath/$trimmed"
    }
}

fun String.hostOrEmpty(): String = toHttpUrlOrNull()?.host.orEmpty()

private val PROXY_HOSTS = setOf("vivibebe.site", "echovideo.to", "krussdomi.com")

fun String.needsLocalProxy(): Boolean {
    val host = hostOrEmpty()
    return PROXY_HOSTS.any { host == it || host.endsWith(".$it") }
}

@Serializable
data class HosterData(
    val slug: String = "",
    val epNum: String = "",
    val serverId: String = "",
    val subTypes: List<String> = emptyList(),
)

@Serializable
data class StreamEntry(
    val lang: String = "",
    val url: String = "",
    val referer: String = "",
    val isM3U8: Boolean = true,
    val label: String = "",
    val embedUrl: String = "",
    val subtitles: List<SubtitleEntry> = emptyList(),
    val thumbnailTrackUrl: String = "",
)

@Serializable
data class SubtitleEntry(
    val url: String = "",
    val label: String = "",
)

// ==============================================================================
// Null-Safe DTO Data Classes (v16 Compliant)
// ==============================================================================

@Serializable
data class BrowseResponseDto(
    val data: List<AnimeItemDto> = emptyList(),
    val hasNext: Boolean = false,
)

@Serializable
data class DetailsResponseDto(
    val anime: AnimeItemDto? = null,
)

@Serializable
data class TitleDto(
    val romaji: String? = null,
    val english: String? = null,
    val native: String? = null,
    val userPreferred: String? = null,
) {
    fun best(): String = english ?: romaji ?: userPreferred ?: native ?: ""
}

@Serializable
data class CoverDto(
    val extraLarge: String? = null,
    val large: String? = null,
    val medium: String? = null,
) {
    fun best(): String? = extraLarge ?: large ?: medium
}

@Serializable
data class StudioDto(val name: String? = null)

@Serializable
data class AnimeItemDto(
    val slug: String? = null,
    val title: TitleDto? = null,
    val coverImage: CoverDto? = null,
    val bannerImage: String? = null,
    val description: String? = null,
    val genres: List<String>? = null,
    val studios: List<StudioDto>? = null,
    val status: String? = null,
    val format: String? = null,
    val year: Int? = null,
    val season: String? = null,
    val totalEpisodes: Int? = null,
    val relations: List<RelationDto>? = null,
) {
    fun toSAnime(): SAnime = SAnime.create().apply {
        title = this@AnimeItemDto.title?.best().orEmpty()
        url = slug.orEmpty()
        thumbnail_url = coverImage?.best() ?: bannerImage
        description = buildDescription()
        genre = genres?.joinToString()
        author = studios?.mapNotNull { it.name }?.joinToString()?.takeIf { it.isNotBlank() }
        status = when (this@AnimeItemDto.status?.uppercase()) {
            "RELEASING" -> SAnime.ONGOING
            "FINISHED" -> SAnime.COMPLETED
            "NOT_YET_RELEASED" -> SAnime.LICENSED
            "HIATUS" -> SAnime.ON_HIATUS
            "CANCELLED" -> SAnime.CANCELLED
            else -> SAnime.UNKNOWN
        }
        fetch_type = FetchType.Episodes
    }

    private fun buildDescription(): String {
        val plot = description?.replace(Regex("<br\\s*/?>"), "\n")?.replace(Regex("<[^>]+>"), "")?.trim()
        val meta = buildList {
            format?.let { add("Format: $it") }
            year?.let { add("Year: $it") }
            season?.let { add("Season: ${it.lowercase().replaceFirstChar { c -> c.uppercase() }}") }
            totalEpisodes?.let { add("Episodes: $it") }
        }.joinToString(" • ")
        return listOf(plot, meta).filter { !it.isNullOrBlank() }.joinToString("\n\n")
    }
}

@Serializable
data class RelationDto(
    val slug: String? = null,
    val title: TitleDto? = null,
    val coverImage: String? = null,
    val bannerImage: String? = null,
    val relationType: String? = null,
)

@Serializable
data class EpisodeDto(
    val number: Float? = null,
    val title: String? = null,
    val seasonNumber: Int? = null,
    val image: String? = null,
    val description: String? = null,
    val airDate: String? = null,
    val isFiller: Boolean? = null,
) {
    fun toSEpisode(slug: String): SEpisode = SEpisode.create().apply {
        val num = number ?: 1f
        val epLabel = if (num == num.toInt().toFloat()) num.toInt().toString() else num.toString()
        val fillerTag = if (isFiller == true) " (Filler)" else ""
        name = "Episode $epLabel${title?.takeIf { it.isNotBlank() }?.let { " - $it" } ?: ""}$fillerTag"
        episode_number = num
        url = "$slug#ep=$epLabel"
        preview_url = image
        summary = description
        date_upload = parseDate(airDate)
        fillermark = isFiller == true
    }

    private fun parseDate(date: String?): Long {
        date ?: return 0L
        return runCatching {
            java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ENGLISH).parse(date)?.time ?: 0L
        }.getOrDefault(0L)
    }
}

@Serializable
data class ServersResponseDto(
    val servers: List<ServerDto> = emptyList(),
)

@Serializable
data class ServerDto(
    val id: String? = null,
    val subTypes: List<String> = emptyList(),
)

@Serializable
data class SourcesResponseDto(
    val sources: List<SourceItemDto> = emptyList(),
    val subtitles: List<ApiSubtitleDto> = emptyList(),
    val embeds: List<EmbedDto> = emptyList(),
    val embedOptions: List<EmbedOptionDto> = emptyList(),
) {
    /**
     * Labels the site shows for each embed. `embedOptions` wins over `embeds` because it
     * carries the player names users actually see (E-Koto, E-Wish, E-Neko, E-Ken).
     */
    private fun labelsByUrl(): Map<String, String> = buildMap {
        embeds.forEach { embed ->
            val url = embed.url ?: return@forEach
            embed.server?.takeIf { it.isNotBlank() }?.let { put(url, it) }
        }
        embedOptions.forEach { option ->
            val url = option.url ?: return@forEach
            option.label?.takeIf { it.isNotBlank() }?.let { put(url, it) }
        }
    }

    private fun captionTracks(): List<ApiSubtitleDto> = subtitles.filter {
        val kind = it.kind?.lowercase()
        kind == null || kind == "captions" || kind == "subtitles"
    }

    fun toStreamEntries(lang: String, proxyBase: String): List<StreamEntry> {
        val labels = labelsByUrl()
        val thumbnailTrackUrl = subtitles
            .firstOrNull { it.kind.equals("thumbnails", ignoreCase = true) }
            ?.let { sub ->
                val raw = sub.file ?: sub.url ?: return@let ""
                resolveProxyUrl(raw, isM3U8 = false, proxyBase = proxyBase)
            }
            .orEmpty()
        val tracks = captionTracks().mapNotNull { sub ->
            val raw = sub.file ?: sub.url ?: return@mapNotNull null
            val resolved = resolveProxyUrl(raw, isM3U8 = false, proxyBase = proxyBase)
            if (resolved.isEmpty()) return@mapNotNull null
            val finalUrl = if (resolved.contains(".vtt") || resolved.contains("?")) {
                resolved
            } else {
                "$resolved?ext=.vtt"
            }
            SubtitleEntry(url = finalUrl, label = sub.label ?: "English")
        }

        val fromSources = sources.mapNotNull { src ->
            val streamUrl = resolveProxyUrl(src.url, isM3U8 = src.isM3U8 ?: true, proxyBase = proxyBase)
            val embedUrl = src.embedUrl?.takeIf { it.startsWith("http") }.orEmpty()
            if (streamUrl.isEmpty() && embedUrl.isEmpty()) return@mapNotNull null

            StreamEntry(
                lang = lang.uppercase(),
                url = streamUrl,
                referer = "https://anikage.cc/",
                isM3U8 = src.isM3U8 ?: true,
                label = src.embedUrl?.let { labels[it] } ?: src.server ?: src.quality.orEmpty(),
                embedUrl = embedUrl,
                subtitles = tracks,
                thumbnailTrackUrl = thumbnailTrackUrl,
            )
        }

        val seenEmbeds = fromSources.mapNotNull { it.embedUrl.takeIf { u -> u.isNotBlank() } }.toMutableSet()
        val fromEmbeds = buildList {
            embedOptions.forEach { option ->
                val url = option.url?.takeIf { it.startsWith("http") && seenEmbeds.add(it) } ?: return@forEach
                add(
                    StreamEntry(
                        lang = lang.uppercase(),
                        referer = "https://anikage.cc/",
                        label = option.label ?: option.key.orEmpty(),
                        embedUrl = url,
                        subtitles = tracks,
                        thumbnailTrackUrl = thumbnailTrackUrl,
                    ),
                )
            }
            embeds.forEach { embed ->
                val url = embed.url?.takeIf { it.startsWith("http") && seenEmbeds.add(it) } ?: return@forEach
                add(
                    StreamEntry(
                        lang = lang.uppercase(),
                        referer = "https://anikage.cc/",
                        label = labels[url] ?: embed.server.orEmpty(),
                        embedUrl = url,
                        subtitles = tracks,
                        thumbnailTrackUrl = thumbnailTrackUrl,
                    ),
                )
            }
        }

        return fromSources + fromEmbeds
    }
}

@Serializable
data class ApiSubtitleDto(
    val file: String? = null,
    val url: String? = null,
    val label: String? = null,
    val kind: String? = null,
)

@Serializable
data class EmbedDto(
    val url: String? = null,
    val server: String? = null,
)

@Serializable
data class EmbedOptionDto(
    val key: String? = null,
    val url: String? = null,
    val label: String? = null,
)

@Serializable
data class FlixcloudEmbedMetaDto(
    val subtitles: List<FlixcloudSubtitleDto>? = null,
    val intro_chapter: FlixcloudChapterDto? = null,
    val outro_chapter: FlixcloudChapterDto? = null,
)

@Serializable
data class FlixcloudSubtitleDto(
    val url: String? = null,
    val language: String? = null,
)

@Serializable
data class FlixcloudChapterDto(
    val start: Double? = null,
    val end: Double? = null,
    val title: String? = null,
)

@Serializable
data class SourceItemDto(
    val embedUrl: String? = null,
    val url: String? = null,
    val quality: String? = null,
    val isM3U8: Boolean? = null,
    val server: String? = null,
)

@Serializable
data class MegaPlaySourcesDto(
    val sources: MegaPlayFileDto? = null,
    val tracks: List<MegaPlayTrackDto> = emptyList(),
)

@Serializable
data class MegaPlayFileDto(
    val file: String? = null,
)

@Serializable
data class MegaPlayTrackDto(
    val file: String? = null,
    val label: String? = null,
    val kind: String? = null,
)
