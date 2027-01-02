package eu.kanade.tachiyomi.animeextension.all.animex.hosts

import android.util.Base64
import eu.kanade.tachiyomi.animeextension.all.animex.AnimexProxy
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.OkHttpClient
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

object ZenResolver : HostResolver {
    override val id = "zen"
    override val displayName = "Zen"

    private val EMBED_DATA_REGEX = Regex("""type:\s*"data",\s*data:\s*(\{.*?\}),?\s*uses:""", RegexOption.DOT_MATCHES_ALL)
    private val PLAYER_URL_REGEX = Regex("""https://flixcloud\.cc/e/[^"\\]+""")

    @Volatile
    private var proxyServer: FlixProxyServer? = null

    @Serializable
    private data class FlixcloudEmbedDataDto(
        val subtitles: List<FlixcloudSubtitleDto>? = null,
    )

    @Serializable
    private data class FlixcloudSubtitleDto(
        val url: String? = null,
        val language: String? = null,
    )

    private fun getOrCreateProxyServer(headers: Headers, playlistKey: ByteArray): FlixProxyServer {
        val current = proxyServer
        if (current != null && current.isAlive) {
            current.updatePlaylistKey(playlistKey)
            return current
        }
        return synchronized(this) {
            val recheck = proxyServer
            if (recheck != null && recheck.isAlive) {
                recheck.updatePlaylistKey(playlistKey)
                recheck
            } else {
                FlixProxyServer(headers, playlistKey).apply {
                    start(fi.iki.elonen.NanoHTTPD.SOCKET_READ_TIMEOUT, false)
                    proxyServer = this
                }
            }
        }
    }

    override suspend fun getVideos(
        slug: String,
        epNum: String,
        type: String,
        subStyle: String,
        client: OkHttpClient,
        baseHeaders: Headers,
        proxy: AnimexProxy,
        json: Json,
        watchPath: String,
    ): List<Video> {
        val path = watchPath.ifBlank { "/watch/$slug-episode-$epNum" }.trimEnd('/')
        val dataUrl = "https://animex.one$path/__data.json?id=$slug"

        val watchHeaders = baseHeaders.newBuilder()
            .set("Referer", "https://animex.one/")
            .set("Accept", "*/*")
            .build()

        val playerUrl = try {
            client.newCall(GET(dataUrl, watchHeaders)).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                PLAYER_URL_REGEX.find(resp.body.string())?.value
            }
        } catch (_: Exception) {
            null
        } ?: return emptyList()

        return extractFlixCloud(playerUrl, type, client, baseHeaders, json)
    }

    private fun extractFlixCloud(
        playerUrl: String,
        type: String,
        client: OkHttpClient,
        baseHeaders: Headers,
        json: Json,
    ): List<Video> {
        val flixHeaders = baseHeaders.newBuilder()
            .set("Accept", "*/*")
            .set("Origin", FlixProxyServer.FLIX_CLOUD_URL)
            .set("Referer", "${FlixProxyServer.FLIX_CLOUD_URL}/")
            .build()

        return try {
            val html = client.newCall(GET(playerUrl, flixHeaders)).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body.string()
            }

            val rawJs = EMBED_DATA_REGEX.find(html)?.groupValues?.get(1) ?: return emptyList()
            val rawJson = jsObjectToJson(rawJs)
            val rootObj = json.parseToJsonElement(rawJson).jsonObject
            val embedDataDto = runCatching {
                json.decodeFromString<FlixcloudEmbedDataDto>(rawJson)
            }.getOrDefault(FlixcloudEmbedDataDto())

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
                GET("${FlixProxyServer.FLIX_CLOUD_URL}/api/m3u8/$token", flixHeaders),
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

            // Execute FlixCloud's w_payload WASM locally (<1ms)
            val wasm = FlixWasm.Instance(Base64.decode(wPayloadB64, Base64.DEFAULT))
            val rawKey = wasm.runR(frag1, frag2, frag3, seed.substring(0, 8).toUInt(16).toInt())

            // Raw-byte PBKDF2-HMAC-SHA256 (1000 iter, 32 bytes) -> XOR with seed -> SHA-256 -> AES-256-CBC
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

            val server = getOrCreateProxyServer(baseHeaders, wasm.playlistKey)

            val subtitleTracks = embedDataDto.subtitles
                ?.mapNotNull { sub ->
                    val subUrl = sub.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                    Track(server.createSubtitleUrl(subUrl), sub.language ?: "Unknown")
                } ?: emptyList()

            val localManifestUrl = server.createProxyUrl(streamUrl, wasm.playlistKey)

            val playlistUtils = PlaylistUtils(client, baseHeaders)
            val categoryLabel = type.uppercase()
            playlistUtils.extractFromHls(
                playlistUrl = localManifestUrl,
                subtitleList = subtitleTracks,
                videoNameGen = { q -> "ZEN: $q ($categoryLabel)" },
            ).ifEmpty {
                listOf(
                    Video(
                        videoUrl = localManifestUrl,
                        videoTitle = "ZEN: Auto ($categoryLabel)",
                        headers = baseHeaders,
                        subtitleTracks = subtitleTracks,
                    ),
                )
            }
        } catch (_: Exception) {
            emptyList()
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

    /**
     * Converts a SvelteKit JavaScript object literal (unquoted keys, single-quoted strings,
     * `void 0` / `undefined` values) into valid JSON while leaving double-quoted strings intact.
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
                            if (next == '\'') {
                                out.append('\'')
                            } else {
                                out.append(sc).append(next)
                            }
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
                    while (i < n && (input[i].isLetterOrDigit() || input[i] == '_' || input[i] == '$')) {
                        i++
                    }
                    val ident = input.substring(start, i)
                    var j = i
                    while (j < n && input[j].isWhitespace()) j++
                    if (j < n && input[j] == ':') {
                        out.append('"').append(ident).append('"')
                    } else if (ident == "undefined") {
                        out.append("null")
                    } else {
                        out.append(ident)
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
}
