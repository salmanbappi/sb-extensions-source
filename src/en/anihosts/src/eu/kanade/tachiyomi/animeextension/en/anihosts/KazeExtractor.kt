package eu.kanade.tachiyomi.animeextension.en.anihosts

import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.TimeStamp
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import fi.iki.elonen.NanoHTTPD
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * Self-contained extractor for AniHosts' "Kaze" server
 * (`https://anihosts.xyz/p/home/embed/mal/<owner>/<ep>` -> `https://flixcloud.cc/e/<id>`).
 * Uses the extension-local [FlixProxyServer] to strip disguised headers and XOR-unscramble segments.
 */
class KazeExtractor(
    private val client: OkHttpClient,
    private val playlistUtils: PlaylistUtils,
    private val baseHeaders: Headers,
    private val siteOrigin: String,
    private val json: Json = Json { ignoreUnknownKeys = true },
) {

    fun videosFromKazePage(kazePageUrl: String, audioLabel: String): List<Video> {
        val kazeHeaders = baseHeaders.newBuilder()
            .set("Referer", "$siteOrigin/")
            .set("Origin", siteOrigin)
            .build()

        val playerUrl = runCatching {
            client.newCall(GET(kazePageUrl, kazeHeaders)).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                PLAYER_URL_REGEX.find(resp.body.string())?.value
            }
        }.getOrNull() ?: return emptyList()

        return extractFlixCloud(playerUrl, audioLabel)
    }

    private fun extractFlixCloud(playerUrl: String, audioLabel: String): List<Video> {
        val flixHeaders = baseHeaders.newBuilder()
            .set("Accept", "*/*")
            .set("Origin", FlixProxyServer.FLIX_CLOUD_URL)
            .set("Referer", "${FlixProxyServer.FLIX_CLOUD_URL}/")
            .build()

        val decHeaders = baseHeaders.newBuilder()
            .set("Accept", "*/*")
            .build()

        return try {
            val html = client.newCall(GET(playerUrl, flixHeaders)).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body.string()
            }

            var xorMask: ByteArray? = null
            val scriptPath = HLS_SCRIPT_REGEX.find(html)?.groupValues?.get(1)
            if (scriptPath != null) {
                val scriptUrl = if (scriptPath.startsWith("http")) scriptPath else "${FlixProxyServer.FLIX_CLOUD_URL}$scriptPath"
                runCatching {
                    val jsContent = client.newCall(GET(scriptUrl, flixHeaders)).execute().use { it.body.string() }
                    xorMask = XOR_MASK_REGEX.find(jsContent)?.groupValues?.get(1)
                        ?.split(",")
                        ?.map { it.trim().toInt().toByte() }
                        ?.takeIf { it.size == 16 }
                        ?.toByteArray()
                }
            }

            val rawJs = EMBED_DATA_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
            val rawJson = jsObjectToJson(rawJs)
            val embedDataDto = runCatching {
                json.decodeFromString<FlixcloudEmbedDataDto>(rawJson)
            }.getOrDefault(FlixcloudEmbedDataDto())

            val server = getOrCreateProxyServer(baseHeaders, xorMask ?: FALLBACK_XOR_MASK)

            val subtitleTracks = embedDataDto.subtitles
                ?.mapNotNull { sub ->
                    val subUrl = sub.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    Track(server.createSubtitleUrl(subUrl), sub.language ?: "Unknown")
                }.orEmpty()

            val timestamps = buildList {
                embedDataDto.intro_chapter?.let { c ->
                    val s = c.start
                    val e = c.end
                    if (s != null && e != null && e > s) {
                        add(TimeStamp(s, e, c.title ?: "Opening", ChapterType.Opening))
                    }
                }
                embedDataDto.outro_chapter?.let { c ->
                    val s = c.start
                    val e = c.end
                    if (s != null && e != null && e > s) {
                        add(TimeStamp(s, e, c.title ?: "Ending", ChapterType.Ending))
                    }
                }
            }

            val embedData = runCatching {
                val obj = json.parseToJsonElement(rawJson).jsonObject.toMutableMap()
                obj.remove("subtitles")
                obj.remove("intro_chapter")
                obj.remove("outro_chapter")
                JsonObject(obj).toString()
            }.getOrDefault(rawJson)

            val tokenDto = client.newCall(
                Request.Builder()
                    .url("${FlixProxyServer.DEC_API}/dec-flixcloud?type=token")
                    .post("""{"data":$embedData}""".toRequestBody("application/json".toMediaTypeOrNull()))
                    .headers(decHeaders)
                    .build(),
            ).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                json.decodeFromString<DecFlixCloudTokenResponseDto>(resp.body.string())
            }

            if (tokenDto.status != 200 || tokenDto.result == null) return emptyList()

            val m3u8Body = client.newCall(
                GET("${FlixProxyServer.FLIX_CLOUD_URL}/api/m3u8/${tokenDto.result.token}", flixHeaders),
            ).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body.string()
            }

            val streamPayload = buildJsonObject {
                putJsonObject("data") {
                    put("context", tokenDto.result.context)
                    put("stream_response", json.parseToJsonElement(m3u8Body).jsonObject)
                }
            }.toString()

            val streamDto = client.newCall(
                Request.Builder()
                    .url("${FlixProxyServer.DEC_API}/dec-flixcloud?type=stream")
                    .post(streamPayload.toRequestBody("application/json".toMediaTypeOrNull()))
                    .headers(decHeaders)
                    .build(),
            ).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                json.decodeFromString<DecFlixCloudStreamResponseDto>(resp.body.string())
            }

            if (streamDto.status != 200 || streamDto.result == null) return emptyList()

            val streamUrl = streamDto.result.stream
            val wPayload = streamDto.result.context["w_payload"]?.jsonPrimitive?.content ?: return emptyList()
            val localManifestUrl = server.createProxyUrl(streamUrl, wPayload)
            val audioTracks = listOf(Track(localManifestUrl, audioLabel))

            playlistUtils.extractFromHls(
                playlistUrl = localManifestUrl,
                subtitleList = subtitleTracks,
                videoNameGen = { q -> "$audioLabel - $q" },
            ).map { video ->
                video.copy(
                    audioTracks = audioTracks,
                    timestamps = timestamps,
                )
            }.ifEmpty {
                listOf(
                    Video(
                        videoUrl = localManifestUrl,
                        videoTitle = "$audioLabel - Auto",
                        subtitleTracks = subtitleTracks,
                        audioTracks = audioTracks,
                        timestamps = timestamps,
                    ),
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    /**
     * Converts a SvelteKit JS object literal (unquoted keys, single-quoted strings,
     * `void 0` / `undefined` values) into valid JSON.
     */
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

    @Serializable
    private data class FlixcloudEmbedDataDto(
        val subtitles: List<FlixcloudSubtitleDto>? = null,
        val intro_chapter: FlixcloudChapterDto? = null,
        val outro_chapter: FlixcloudChapterDto? = null,
    )

    @Serializable
    private data class FlixcloudSubtitleDto(
        val url: String? = null,
        val language: String? = null,
    )

    @Serializable
    private data class FlixcloudChapterDto(
        val start: Double? = null,
        val end: Double? = null,
        val title: String? = null,
    )

    @Serializable
    private data class DecFlixCloudTokenResponseDto(
        val status: Int = 0,
        val result: DecFlixCloudTokenResultDto? = null,
    )

    @Serializable
    private data class DecFlixCloudTokenResultDto(
        val token: String = "",
        val context: JsonObject,
    )

    @Serializable
    private data class DecFlixCloudStreamResponseDto(
        val status: Int = 0,
        val result: DecFlixCloudStreamResultDto? = null,
    )

    @Serializable
    private data class DecFlixCloudStreamResultDto(
        val stream: String = "",
        val context: JsonObject,
    )

    companion object {
        private val EMBED_DATA_REGEX = Regex("""type:\s*"data",\s*data:\s*(\{.*?\}),?\s*uses:""", RegexOption.DOT_MATCHES_ALL)
        private val HLS_SCRIPT_REGEX = Regex("""<script[^>]+src="([^"]*hls[^"]*\.js[^"]*)"""", RegexOption.IGNORE_CASE)
        private val XOR_MASK_REGEX = Regex("""new\s+Uint8Array\(\[([\d,\s]+)\]\)""")
        private val PLAYER_URL_REGEX = Regex("""https://flixcloud\.cc/e/[^"\\]+""")

        /** Live 16-byte mask observed in flixcloud.cc/artplayer-new/hls.js?v=105. */
        private val FALLBACK_XOR_MASK = intArrayOf(
            154, 4, 240, 121, 152, 64, 66, 134,
            171, 146, 230, 91, 224, 136, 95, 149,
        ).map { it.toByte() }.toByteArray()

        @Volatile
        private var proxyServer: FlixProxyServer? = null

        private fun getOrCreateProxyServer(headers: Headers, mask: ByteArray): FlixProxyServer {
            val current = proxyServer
            if (current != null && current.isAlive) {
                current.updateSegmentMask(mask)
                return current
            }
            return synchronized(this) {
                val recheck = proxyServer
                if (recheck != null && recheck.isAlive) {
                    recheck.updateSegmentMask(mask)
                    recheck
                } else {
                    FlixProxyServer(headers, mask).apply {
                        start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
                        proxyServer = this
                    }
                }
            }
        }
    }
}
