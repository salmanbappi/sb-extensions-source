package eu.kanade.tachiyomi.multisrc.anikototheme

import android.util.Base64
import android.util.Log
import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.multisrc.anikototheme.dto.MapperServerDto
import eu.kanade.tachiyomi.multisrc.anikototheme.dto.MegaPlaySourcesDto
import eu.kanade.tachiyomi.multisrc.anikototheme.dto.ServerResponseDto
import extensions.utils.WebViewFetcher
import keiyoushi.network.get
import keiyoushi.utils.parseAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import java.nio.charset.StandardCharsets
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.time.Duration.Companion.seconds

class AnikotoExtractor(
    private val theme: AnikotoTheme,
    private val webViewFetcher: WebViewFetcher? = null,
) {
    private val json by lazy {
        Json {
            ignoreUnknownKeys = true
            isLenient = true
        }
    }

    private val mapperClient by lazy {
        theme.client.newBuilder()
            .connectTimeout(4.seconds)
            .readTimeout(6.seconds)
            .build()
    }

    private fun isWafBlockedHost(url: String): Boolean = url.contains("mewstream.buzz", ignoreCase = true) ||
        url.contains("voltara.click", ignoreCase = true) ||
        url.contains("zaptrix.buzz", ignoreCase = true)

    /**
     * Fetches text via OkHttp, falling back to the app's WebView when a CDN host returns a
     * Cloudflare/WAF challenge (403/429/503) or fails transport.
     */
    private fun fetchString(url: String, headers: Headers): String {
        if (isWafBlockedHost(url) && webViewFetcher != null) {
            return webViewFetcher.fetchText(url)
        }
        val response = try {
            theme.playlistClient.newCall(Request.Builder().url(url).headers(headers).build()).execute()
        } catch (e: Exception) {
            val fallback = webViewFetcher ?: throw e
            Log.w(TAG, "fetchString: ${e.message?.take(60)} — retrying via WebView (${url.take(60)})")
            return fallback.fetchText(url)
        }
        response.use {
            if (it.isSuccessful) return it.body.string()
            if (webViewFetcher != null && it.code in BROWSER_FALLBACK_CODES) {
                Log.w(TAG, "fetchString: HTTP ${it.code} — retrying via WebView (${url.take(60)})")
                return webViewFetcher.fetchText(url)
            }
            throw RuntimeException("HTTP ${it.code}")
        }
    }

    private suspend fun getEmbedLink(serverId: String, epUrl: String): String {
        val listHeaders = theme.headers.newBuilder().apply {
            add("Accept", "application/json, text/javascript, */*; q=0.01")
            add("Referer", theme.baseUrl + epUrl)
            add("X-Requested-With", "XMLHttpRequest")
        }.build()

        return theme.client.get("${theme.baseUrl}/ajax/server?get=$serverId", listHeaders)
            .use { response ->
                if (!response.isSuccessful) throw Exception("Server API returned HTTP ${response.code}")
                response.parseAs<ServerResponseDto>().result.url
            }
    }

    suspend fun fetchMapperServers(episode: SEpisode): List<AnikotoTheme.VideoData> {
        val epUrlStr = episode.url
        val malId = epUrlStr.substringAfter("&mal=", "").substringBefore("&")
            .takeIf { it.isNotEmpty() } ?: return emptyList()
        val slug = epUrlStr.substringAfter("&slug=", "").substringBefore("&")
            .takeIf { it.isNotEmpty() } ?: return emptyList()
        val ts = epUrlStr.substringAfter("&ts=", "").substringBefore("&")
            .takeIf { it.isNotEmpty() } ?: return emptyList()

        val apiUrl = "${theme.mapperUrl}/mal/$malId/$slug/$ts"

        return try {
            val mapperHeaders = theme.headers.newBuilder().apply {
                add("Accept", "application/json, text/javascript, */*; q=0.01")
                add("Referer", "${theme.baseUrl}/")
                add("Origin", theme.baseUrl)
            }.build()

            mapperClient.get(apiUrl, mapperHeaders).use { apiResponse ->
                val mapperJson = apiResponse.parseAs<Map<String, MapperServerDto?>>()

                mapperJson.keys
                    .filter { !it.equals("status", true) }
                    .map { theme.mapMapperServerName(it) }
                    .also { theme.updateDiscoveredServers(it, isMapper = true) }

                theme.updateDiscoveredTypes(listOf("H-Sub", "A-Dub"))

                val servers = mutableListOf<AnikotoTheme.VideoData>()

                for ((key, serverDto) in mapperJson) {
                    if (key.equals("status", true)) continue
                    val serverName = theme.mapMapperServerName(key)

                    listOf("sub" to "H-Sub", "dub" to "A-Dub").forEach { (typeKey, typeLabel) ->
                        val linkDto = when (typeKey) {
                            "sub" -> serverDto?.sub
                            "dub" -> serverDto?.dub
                            else -> null
                        } ?: return@forEach

                        val linkId = linkDto.url?.takeIf { it.isNotBlank() } ?: return@forEach

                        if (!theme.hostToggle.contains(serverName)) return@forEach
                        if (!theme.isTypeEnabled(typeLabel, theme.typeToggle)) return@forEach

                        servers.add(AnikotoTheme.VideoData(typeLabel, linkId, serverName))
                    }
                }

                servers
            }
        } catch (e: Exception) {
            Log.e(TAG, "Mapper API failed: ${e.message}")
            emptyList()
        }
    }

    /**
     * Resolves [server] into a proxy-backed [LocalProxyServer.AudioStream] containing verified
     * variant playlists, optional separate `#EXT-X-MEDIA:TYPE=AUDIO` renditions, subtitles, skip
     * timestamps, and thumbnail VTT metadata.
     */
    suspend fun extractStream(
        server: AnikotoTheme.VideoData,
        epUrl: String,
        streamId: String,
    ): LocalProxyServer.AudioStream? = try {
        val embedLink = if (server.serverId.startsWith("http")) {
            server.serverId
        } else {
            getEmbedLink(server.serverId, epUrl)
        }
        extractStreamFromEmbed(embedLink, server, epUrl, streamId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "Failed to extract stream from ${server.serverName}: ${e.message}")
        null
    }

    /** Full re-resolve entry point used by [LocalProxyServer] when variant + master expire. */
    suspend fun reResolveStream(stale: LocalProxyServer.AudioStream): LocalProxyServer.AudioStream? {
        val server = AnikotoTheme.VideoData(
            type = stale.audioType,
            serverId = stale.serverId,
            serverName = stale.hosterName,
        )
        return try {
            val embedUrl = stale.iframeUrl.takeIf { it.startsWith("http") }
                ?: if (stale.serverId.startsWith("http")) {
                    stale.serverId
                } else if (stale.serverId.isNotBlank()) {
                    getEmbedLink(stale.serverId, stale.epUrl)
                } else {
                    return null
                }
            extractStreamFromEmbed(embedUrl, server, stale.epUrl, stale.streamId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Full re-resolve failed for ${stale.hosterName}/${stale.audioType}: ${e.message}")
            null
        }
    }

    private suspend fun extractStreamFromEmbed(
        embedLink: String,
        server: AnikotoTheme.VideoData,
        epUrl: String,
        streamId: String,
    ): LocalProxyServer.AudioStream? = when {
        isKiwiStream(server.serverName, embedLink) ->
            extractKiwiStream(embedLink, server, epUrl, streamId)

        isDirectPlaylist(embedLink) ->
            extractDirectStream(
                m3u8Url = embedLink,
                iframeUrl = embedLink,
                server = server,
                epUrl = epUrl,
                streamId = streamId,
                referer = "${theme.baseUrl}/",
            )

        isMegaPlayServer(server.serverName) || isMegaPlayUrl(embedLink) ->
            extractMegaPlayStream(embedLink, server, epUrl, streamId)

        else -> {
            Log.w(TAG, "No extractor for ${server.serverName}: $embedLink")
            null
        }
    }

    /** Direct (non-proxy) extraction fallback when the user disables Local Proxy in settings. */
    suspend fun extractVideo(server: AnikotoTheme.VideoData, epUrl: String): List<Video> = try {
        val embedLink = if (server.serverId.startsWith("http")) {
            server.serverId
        } else {
            getEmbedLink(server.serverId, epUrl)
        }

        val videos = when {
            isKiwiStream(server.serverName, embedLink) ->
                extractFromKiwi(embedLink, server)

            isDirectPlaylist(embedLink) ->
                extractDirectM3u8(embedLink, server)

            isMegaPlayServer(server.serverName) || isMegaPlayUrl(embedLink) ->
                extractFromMegaPlay(embedLink, server)

            else -> {
                Log.w(TAG, "No extractor for ${server.serverName}: $embedLink")
                emptyList()
            }
        }

        videos.map { video ->
            video.copy(
                mpvArgs = video.mpvArgs.filterNot { it.first == "demuxer-lavf-o" } +
                    ("demuxer-lavf-o" to "force_mpegts=1"),
                ffmpegStreamArgs = video.ffmpegStreamArgs.filterNot { it.first == "force_mpegts" } +
                    ("force_mpegts" to "1"),
            )
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.e(TAG, "Failed to extract from ${server.serverName}: ${e.message}")
        emptyList()
    }

    private fun isKiwiStream(serverName: String, embedUrl: String): Boolean = serverName.contains("Kiwi", ignoreCase = true) && embedUrl.contains("#")

    private fun extractFromKiwi(embedUrl: String, server: AnikotoTheme.VideoData): List<Video> {
        val m3u8Url = decodeKiwiUrl(embedUrl) ?: return emptyList()
        return extractDirectM3u8(m3u8Url, server, referer = "https://vibeplayer.site/")
    }

    private suspend fun extractKiwiStream(
        embedUrl: String,
        server: AnikotoTheme.VideoData,
        epUrl: String,
        streamId: String,
    ): LocalProxyServer.AudioStream? {
        val m3u8Url = decodeKiwiUrl(embedUrl) ?: return null
        return extractDirectStream(
            m3u8Url = m3u8Url,
            iframeUrl = embedUrl,
            server = server,
            epUrl = epUrl,
            streamId = streamId,
            referer = "https://vibeplayer.site/",
        )
    }

    private fun decodeKiwiUrl(embedUrl: String): String? {
        val fragment = embedUrl.substringAfter("#", "")
        if (fragment.isBlank()) return null
        return runCatching {
            String(Base64.decode(fragment, Base64.DEFAULT), Charsets.ISO_8859_1)
        }.getOrNull()?.takeIf { it.startsWith("http") }
    }

    // ======================== MegaPlay ========================

    private fun isMegaPlayServer(serverName: String): Boolean {
        val name = serverName.lowercase().replace(" ", "").replace("-", "")
        return name in setOf("vidstream2", "hd1", "hd2") ||
            name.contains("vidstream") ||
            name.contains("hd1") ||
            name.contains("hd2")
    }

    private fun isDirectPlaylist(url: String): Boolean = url.toHttpUrlOrNull()?.encodedPath?.endsWith(".m3u8", ignoreCase = true)
        ?: url.substringBefore('?').endsWith(".m3u8", ignoreCase = true)

    private fun isMegaPlayUrl(url: String): Boolean = url.contains("/stream/", ignoreCase = true)

    private data class MegaPlaySourcesData(
        val masterM3u8: String,
        val masterText: String,
        val dto: MegaPlaySourcesDto,
        val host: String,
    )

    private fun buildSCandidates(iframeUrl: String, pageHtml: String): List<String> {
        val fromUrl = iframeUrl.toHttpUrlOrNull()?.queryParameter("s")?.takeIf { it.isNotEmpty() }
        return buildList {
            fromUrl?.let(::add)
            SC_IN_PAGE_JS.findAll(pageHtml).forEach { add(it.groupValues[1]) }
            SC_IN_PAGE_URL.findAll(pageHtml).forEach { add(it.groupValues[1]) }
            add("bcdn")
            add("tcdn")
            add("")
        }.distinct().take(6)
    }

    private fun fetchMegaPlaySourcesData(embedUrl: String): MegaPlaySourcesData {
        val host = try {
            embedUrl.toHttpUrl().host
        } catch (_: Exception) {
            "megaplay.buzz"
        }

        val pageHeaders = theme.headers.newBuilder()
            .set("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .set("X-Requested-With", "XMLHttpRequest")
            .set("Referer", "${theme.baseUrl}/")
            .build()

        val pageBody = fetchString(embedUrl, pageHeaders)
        val mediaId = parseMegaPlayMediaId(pageBody)
            ?: throw Exception("Failed to find MegaPlay media ID")

        val apiHeaders = theme.headers.newBuilder().apply {
            set("Accept", "application/json,*/*")
            set("X-Requested-With", "XMLHttpRequest")
            set("Referer", embedUrl)
            set("Origin", "https://$host")
        }.build()

        val sCandidates = buildSCandidates(embedUrl, pageBody)
        var lastError = "no candidates"

        for (s in sCandidates) {
            for (endpoint in SOURCES_ENDPOINTS) {
                val url = buildMegaPlayGetSourcesUrl(host, endpoint, mediaId, s)
                val body = try {
                    fetchString(url, apiHeaders)
                } catch (e: Exception) {
                    lastError = "$endpoint s=${s.ifEmpty { "-" }}: ${e.message}"
                    continue
                }

                val dto = try {
                    json.decodeFromString<MegaPlaySourcesDto>(body)
                } catch (e: Exception) {
                    lastError = "$endpoint decode: ${e.message}"
                    continue
                }

                val m3u8 = processMegaPlaySource(dto.enc, dto.sources) ?: run {
                    lastError = "$endpoint no source"
                    continue
                }

                val masterHeaders = theme.headers.newBuilder()
                    .set("Referer", "https://$host/")
                    .set("Origin", "https://$host")
                    .set("Accept", "*/*")
                    .build()

                val masterText = try {
                    fetchString(m3u8, masterHeaders)
                } catch (e: Exception) {
                    val altHost = m3u8.toHttpUrlOrNull()?.host ?: host
                    val altHeaders = masterHeaders.newBuilder()
                        .set("Referer", "https://$altHost/")
                        .set("Origin", "https://$altHost")
                        .build()
                    try {
                        fetchString(m3u8, altHeaders)
                    } catch (e2: Exception) {
                        lastError = "$endpoint master: ${e2.message}"
                        continue
                    }
                }

                if (!masterText.trimStart().startsWith("#EXTM3U")) {
                    lastError = "$endpoint master is not m3u8"
                    continue
                }

                return MegaPlaySourcesData(m3u8, masterText, dto, host)
            }
        }

        throw Exception("MegaPlay: no valid m3u8 ($lastError)")
    }

    private suspend fun extractMegaPlayStream(
        embedUrl: String,
        server: AnikotoTheme.VideoData,
        epUrl: String,
        streamId: String,
    ): LocalProxyServer.AudioStream? {
        val data = fetchMegaPlaySourcesData(embedUrl)
        val vidHeaders = theme.headers.newBuilder()
            .set("Referer", "https://${data.host}/")
            .set("Origin", "https://${data.host}")
            .set("Accept", "*/*")
            .build()

        val subtitles = data.dto.tracks
            ?.filter { it.label.isNotBlank() && it.kind != THUMBNAILS_KIND && it.file.startsWith("http") }
            ?.sortedByDescending { it.file.substringBefore('?').endsWith(".ass", ignoreCase = true) }
            ?.distinctBy { it.label.lowercase() }
            ?.map { LocalProxyServer.SubtitleData(it.file, it.label, inferLang(it.label)) }
            .orEmpty()

        val thumbnailsVtt = data.dto.tracks
            ?.firstOrNull { it.kind == THUMBNAILS_KIND }
            ?.file
            .orEmpty()

        val skipTimeStamps = buildSkipTimeStamps(data.dto)

        val (variants, audioTracks, extraSubs) = loadHlsStreamAssets(
            data.masterText,
            data.masterM3u8,
            vidHeaders,
            server.type,
        )
        if (variants.isEmpty()) return null

        val allSubtitles = (subtitles + extraSubs).distinctBy { it.label.lowercase() }
        val audioLabel = server.type.ifBlank { "Sub" }

        return LocalProxyServer.AudioStream(
            streamId = streamId,
            audioType = server.type.ifBlank { "sub" }.lowercase(),
            audioLabel = audioLabel,
            hosterName = server.serverName,
            variants = variants,
            audioTracks = audioTracks,
            subtitles = allSubtitles,
            headers = vidHeaders,
            iframeUrl = embedUrl,
            thumbnailsVttUrl = thumbnailsVtt.ifBlank { null },
            timestamps = skipTimeStamps,
            serverId = server.serverId,
            epUrl = epUrl,
        )
    }

    private suspend fun extractDirectStream(
        m3u8Url: String,
        iframeUrl: String,
        server: AnikotoTheme.VideoData,
        epUrl: String,
        streamId: String,
        referer: String,
    ): LocalProxyServer.AudioStream? {
        val vidHeaders = theme.headers.newBuilder()
            .set("Referer", referer)
            .set("Accept", "*/*")
            .build()
        val masterText = fetchString(m3u8Url, vidHeaders)
        if (!masterText.trimStart().startsWith("#EXTM3U")) return null

        val (variants, audioTracks, extraSubs) = loadHlsStreamAssets(
            masterText,
            m3u8Url,
            vidHeaders,
            server.type,
        )
        if (variants.isEmpty()) return null

        return LocalProxyServer.AudioStream(
            streamId = streamId,
            audioType = server.type.ifBlank { "sub" }.lowercase(),
            audioLabel = server.type.ifBlank { "Sub" },
            hosterName = server.serverName,
            variants = variants,
            audioTracks = audioTracks,
            subtitles = extraSubs,
            headers = vidHeaders,
            iframeUrl = iframeUrl,
            serverId = server.serverId,
            epUrl = epUrl,
        )
    }

    private data class HlsAssets(
        val variants: List<LocalProxyServer.VariantData>,
        val audioTracks: List<LocalProxyServer.AudioRenditionData>,
        val subtitles: List<LocalProxyServer.SubtitleData>,
    )

    private suspend fun loadHlsStreamAssets(
        masterText: String,
        masterUrl: String,
        headers: Headers,
        audioType: String = "",
    ): HlsAssets {
        val parsedVariants = HlsPlaylistParser.parseMasterPlaylist(masterText, masterUrl)
        val parsedAudio = filterAudioByType(
            HlsPlaylistParser.parseAudioRenditions(masterText, masterUrl),
            audioType,
            nameOf = { it.name },
            langOf = { it.language },
        )
        val parsedSubs = HlsPlaylistParser.parseSubtitleRenditions(masterText, masterUrl)
            .map { LocalProxyServer.SubtitleData(it.url, it.name, it.language.ifBlank { inferLang(it.name) }) }

        if (parsedVariants.isEmpty()) {
            // Single-variant media playlist
            val segs = HlsPlaylistParser.parseVariantSegments(masterText, masterUrl)
            val initMap = HlsPlaylistParser.parseInitMap(masterText, masterUrl)
            val single = if (segs.isNotEmpty()) {
                listOf(
                    LocalProxyServer.VariantData(
                        quality = "Video",
                        bandwidth = 0,
                        resolution = 0,
                        segments = segs,
                        playlistUrl = masterUrl,
                        masterUrl = masterUrl,
                        initMapUrl = initMap,
                    ),
                )
            } else {
                emptyList()
            }
            return HlsAssets(single, emptyList(), parsedSubs)
        }

        val variantDataList = coroutineScope {
            parsedVariants.map { vi ->
                async(Dispatchers.IO) {
                    variantSemaphore.withPermit {
                        try {
                            val varText = fetchString(vi.url, headers)
                            val segs = HlsPlaylistParser.parseVariantSegments(varText, vi.url)
                            val initMap = HlsPlaylistParser.parseInitMap(varText, vi.url)
                            if (segs.isNotEmpty()) {
                                LocalProxyServer.VariantData(
                                    quality = theme.cleanHlsQuality(vi.quality),
                                    bandwidth = vi.bandwidth,
                                    resolution = vi.resolution,
                                    segments = segs,
                                    playlistUrl = vi.url,
                                    masterUrl = masterUrl,
                                    initMapUrl = initMap,
                                )
                            } else {
                                null
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            Log.e(TAG, "Variant ${vi.quality} fetch failed: ${e.message}")
                            null
                        }
                    }
                }
            }.awaitAll().filterNotNull()
                .sortedByDescending { it.bandwidth }
                .distinctBy { it.quality }
        }

        val audioDataList = parsedAudio.map { ar ->
            LocalProxyServer.AudioRenditionData(
                name = ar.name,
                language = ar.language,
                playlistUrl = ar.url,
                masterUrl = masterUrl,
            )
        }

        return HlsAssets(variantDataList, audioDataList, parsedSubs)
    }

    private suspend fun extractFromMegaPlay(
        embedUrl: String,
        server: AnikotoTheme.VideoData,
    ): List<Video> {
        val data = fetchMegaPlaySourcesData(embedUrl)

        val tracks = data.dto.tracks
            ?.filter { it.label.isNotBlank() && it.kind != THUMBNAILS_KIND }
            ?.sortedByDescending { it.file.substringBefore('?').endsWith(".ass", ignoreCase = true) }
            ?.distinctBy { it.label.lowercase() }
            ?.map { Track(it.file, it.label) }
            .orEmpty()

        val thumbnailsVtt = data.dto.tracks
            ?.firstOrNull { it.kind == THUMBNAILS_KIND }
            ?.file
            .orEmpty()

        val skipTimeStamps = buildSkipTimeStamps(data.dto)

        val vidHeaders = theme.headers.newBuilder()
            .set("Referer", "https://${data.host}/")
            .set("Origin", "https://${data.host}")
            .build()

        val videos = theme.playlistUtils.extractFromHls(
            data.masterM3u8,
            videoNameGen = { quality -> videoLabel(server, theme.cleanHlsQuality(quality)) },
            subtitleList = tracks,
            referer = "https://${data.host}/",
            masterHeaders = vidHeaders,
            videoHeaders = vidHeaders,
        )

        return videos.map {
            it.copy(
                audioTracks = filterAudioByType(it.audioTracks, server.type, nameOf = { t -> t.lang }),
                timestamps = skipTimeStamps.ifEmpty { it.timestamps },
                internalData = thumbnailsVtt,
            )
        }
    }

    private fun buildSkipTimeStamps(dto: MegaPlaySourcesDto): List<TimeStamp> = buildList {
        dto.intro?.takeIf { it.start != 0 || it.end != 0 }?.let {
            add(TimeStamp(it.start.toDouble(), it.end.toDouble(), name = "Intro", type = ChapterType.Opening))
        }
        dto.outro?.takeIf { it.start != 0 || it.end != 0 }?.let {
            add(TimeStamp(it.start.toDouble(), it.end.toDouble(), name = "Outro", type = ChapterType.Ending))
        }
    }

    private fun videoLabel(server: AnikotoTheme.VideoData, quality: String): String {
        val type = server.type.takeIf { it.isNotBlank() } ?: return quality
        return "$type - $quality"
    }

    private fun inferLang(label: String): String = when {
        label.contains("English", ignoreCase = true) -> "eng"
        label.contains("Spanish", ignoreCase = true) -> "spa"
        label.contains("French", ignoreCase = true) -> "fra"
        label.contains("German", ignoreCase = true) -> "deu"
        label.contains("Portuguese", ignoreCase = true) -> "por"
        label.contains("Japanese", ignoreCase = true) -> "jpn"
        else -> "und"
    }

    private fun <T> filterAudioByType(
        tracks: List<T>,
        audioType: String,
        nameOf: (T) -> String,
        langOf: (T) -> String = { "" },
    ): List<T> {
        if (tracks.isEmpty()) return tracks
        val type = audioType.lowercase(Locale.ROOT)
        val isSub = type.contains("sub")
        val isDub = type.contains("dub")
        if (!isSub && !isDub) return tracks

        val preferred = when {
            isSub -> tracks.filter { isJapaneseAudio(nameOf(it), langOf(it)) && !isEnglishAudio(nameOf(it), langOf(it)) }
            else -> tracks.filter { isEnglishAudio(nameOf(it), langOf(it)) && !isJapaneseAudio(nameOf(it), langOf(it)) }
        }
        if (preferred.isNotEmpty()) return preferred

        // Fallback: drop the opposite language when upstream doesn't tag the expected track cleanly
        val withoutOpposite = when {
            isSub -> tracks.filterNot { isEnglishAudio(nameOf(it), langOf(it)) }
            else -> tracks.filterNot { isJapaneseAudio(nameOf(it), langOf(it)) }
        }
        return withoutOpposite.ifEmpty { tracks }
    }

    private fun isJapaneseAudio(name: String, language: String): Boolean {
        val lang = language.trim().lowercase(Locale.ROOT)
        val label = name.trim().lowercase(Locale.ROOT)
        return lang == "ja" || lang == "jp" || lang == "jpn" ||
            lang.startsWith("ja-") || lang.startsWith("jpn-") ||
            label.contains("japanese") || JAPANESE_TOKEN_REGEX.containsMatchIn(label)
    }

    private fun isEnglishAudio(name: String, language: String): Boolean {
        val lang = language.trim().lowercase(Locale.ROOT)
        val label = name.trim().lowercase(Locale.ROOT)
        return lang == "en" || lang == "eng" ||
            lang.startsWith("en-") || lang.startsWith("eng-") ||
            label.contains("english") || ENGLISH_TOKEN_REGEX.containsMatchIn(label)
    }

    private fun parseMegaPlayMediaId(html: String): String? {
        val dataId = DATA_ID_REGEX.find(html)?.groupValues?.get(1)?.trim()
        if (!dataId.isNullOrBlank()) return dataId
        return FILE_ID_REGEX.find(html)?.groupValues?.get(1)
    }

    private fun buildMegaPlayGetSourcesUrl(host: String, endpoint: String, id: String, s: String): String {
        val urlBuilder = "https://$host/stream/$endpoint".toHttpUrl().newBuilder()
            .addQueryParameter("id", id)
            .addQueryParameter("st", "other")
        if (s.isNotEmpty()) {
            urlBuilder.addQueryParameter("s", s)
        }
        return urlBuilder.build().toString()
    }

    private fun processMegaPlaySource(enc: String?, source: String?): String? {
        var m3u8: String? = null
        var wasDecrypted = false

        if (!enc.isNullOrBlank()) {
            try {
                val keyBytes = ByteArray(32)
                val keySrc = MEGAPLAY_AES_KEY.toByteArray(StandardCharsets.UTF_8)
                System.arraycopy(keySrc, 0, keyBytes, 0, keySrc.size.coerceAtMost(32))

                val iv = MEGAPLAY_AES_IV.toByteArray(StandardCharsets.UTF_8)

                val encrypted = Base64.decode(
                    enc.replace('-', '+').replace('_', '/'),
                    Base64.DEFAULT,
                )

                if (encrypted.isNotEmpty() && encrypted.size % 16 == 0) {
                    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                    cipher.init(
                        Cipher.DECRYPT_MODE,
                        SecretKeySpec(keyBytes, "AES"),
                        IvParameterSpec(iv),
                    )
                    val decrypted = cipher.doFinal(encrypted)
                    val jsonBody = String(decrypted, StandardCharsets.UTF_8)

                    val fileMatch = FILE_JSON_REGEX.find(jsonBody)
                    if (fileMatch != null) {
                        m3u8 = fileMatch.groupValues[1]
                        wasDecrypted = true
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "MegaPlay AES decrypt failed: ${e.message}")
            }
        }

        if (m3u8.isNullOrBlank()) {
            m3u8 = source
        }

        if (m3u8.isNullOrBlank()) return null

        if (!wasDecrypted || TOKEN_PARAM_REGEX.containsMatchIn(m3u8)) {
            return m3u8
        }

        val match = PATH_KEY_REGEX.find(m3u8) ?: return m3u8

        val pathKey = "${match.groupValues[1].lowercase()}/${match.groupValues[2].lowercase()}"
        val expiry = (System.currentTimeMillis() / 1000) + 90
        val payload = "$expiry|$pathKey"

        return try {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(MEGAPLAY_TOKEN_SECRET.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
            val signatureBytes = mac.doFinal(payload.toByteArray(StandardCharsets.UTF_8))
            val signature = Base64.encodeToString(signatureBytes, Base64.URL_SAFE or Base64.NO_WRAP)
                .trimEnd('=')

            val payloadB64 = Base64.encodeToString(
                payload.toByteArray(StandardCharsets.UTF_8),
                Base64.URL_SAFE or Base64.NO_WRAP,
            ).trimEnd('=')

            val token = "$payloadB64.$signature"

            m3u8.toHttpUrl().newBuilder()
                .setQueryParameter("token", token)
                .build()
                .toString()
        } catch (e: Exception) {
            Log.e(TAG, "MegaPlay token generation failed: ${e.message}")
            m3u8
        }
    }

    // ======================== Direct fallback ========================

    private fun extractDirectM3u8(
        m3u8Url: String,
        server: AnikotoTheme.VideoData,
        referer: String = "${theme.baseUrl}/",
    ): List<Video> {
        val vidHeaders = theme.headers.newBuilder()
            .set("Referer", referer)
            .build()

        return theme.playlistUtils.extractFromHls(
            m3u8Url,
            videoNameGen = { quality -> videoLabel(server, theme.cleanHlsQuality(quality)) },
            referer = referer,
            masterHeaders = vidHeaders,
            videoHeaders = vidHeaders,
        ).map { video ->
            video.copy(
                audioTracks = filterAudioByType(video.audioTracks, server.type, nameOf = { t -> t.lang }),
            )
        }
    }

    companion object {
        private const val TAG = "AnikotoExtractor"
        private const val MEGAPLAY_AES_KEY = "i?LMTAx0Q6,:}50U"
        private const val MEGAPLAY_AES_IV = "W0;27ToaUpl_P%'c"
        private const val MEGAPLAY_TOKEN_SECRET = "MpCdnT0k3n!9f2K#xQ7vL5mR8wN1pY4s"
        private const val THUMBNAILS_KIND = "thumbnails"

        private val SOURCES_ENDPOINTS = listOf("getSourcesNew", "getSources")
        private val BROWSER_FALLBACK_CODES = setOf(403, 503)
        private val SC_IN_PAGE_JS = Regex(""""([a-z0-9_]{2,12})"!==s""")
        private val SC_IN_PAGE_URL = Regex("""[?&]s=([a-z0-9_]{2,12})""")
        private val variantSemaphore = Semaphore(6)

        private val DATA_ID_REGEX = Regex("""data-id=["']([^"']+)["']""", RegexOption.IGNORE_CASE)
        private val FILE_ID_REGEX = Regex("""File\s+(\d+)""", RegexOption.IGNORE_CASE)
        private val FILE_JSON_REGEX = Regex(""""file"\s*:\s*"([^"]+)"""")
        private val TOKEN_PARAM_REGEX = Regex("""[?&]token=""", RegexOption.IGNORE_CASE)
        private val PATH_KEY_REGEX = Regex("""/([a-f0-9]{32})/([a-f0-9]{32})/""", RegexOption.IGNORE_CASE)
        private val JAPANESE_TOKEN_REGEX = Regex("""\b(ja|jp|jpn)\b""")
        private val ENGLISH_TOKEN_REGEX = Regex("""\b(en|eng)\b""")
    }
}
