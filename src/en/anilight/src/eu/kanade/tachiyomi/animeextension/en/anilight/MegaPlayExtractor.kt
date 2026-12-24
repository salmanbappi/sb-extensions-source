package eu.kanade.tachiyomi.animeextension.en.anilight

import android.util.Base64
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.lib.playlistutils.PlaylistUtils
import eu.kanade.tachiyomi.network.GET
import keiyoushi.utils.parseAs
import kotlinx.serialization.Serializable
import okhttp3.Headers
import okhttp3.OkHttpClient
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Resolves the MegaPlay embeds AniLight hands out as
 * `https://megaplay.buzz/stream/s-2/<id>/<sub|dub>` (the website's "Meg"
 * server, and its default player whenever an episode has an `embed_url`).
 *
 * Chain (reverse engineered from `lib/newclient.min.js`, 2026-09-19):
 *  1. stream page  -> `data-id="<streamId>"`
 *  2. `/stream/getSources?id=<streamId>&id=<streamId>` -> JSON with `tracks`
 *     and either a plain `sources.file` or an AES-256-CBC `enc` blob whose
 *     plaintext is `{"file":"<master.m3u8>"}`.
 *  3. The key is the literal `"i?LMTAx0Q6,:}50U"` right-padded with zeroes to
 *     32 bytes and the IV is the literal `"W0;27ToaUpl_P%'c"`; the ciphertext
 *     is base64url. MegaPlay rotates this pair occasionally, so a decrypt
 *     failure re-reads the current literals from `newclient.min.js` (the
 *     `trustAesKey`/`trustAesIv` fallbacks) and retries.
 *
 * The m3u8 CDN behind it 403s unless the request carries the megaplay referer,
 * so every request from here does; that referer is also what the returned
 * [Video]s advertise, because [aniyomi.lib.m3u8server.M3u8Integration] copies
 * `Referer` and `User-Agent` onto the local relay's upstream fetches.
 */
class MegaPlayExtractor(
    private val client: OkHttpClient,
    private val playlistUtils: PlaylistUtils,
    private val streamProxy: AniLightStreamProxy,
) {

    fun videosFromEmbed(embedUrl: String, isDub: Boolean): List<Video> {
        val streamId = fetchStreamId(embedUrl) ?: return emptyList()
        val sources = fetchSources(streamId, embedUrl) ?: return emptyList()
        val fileUrl = resolveFileUrl(sources) ?: return emptyList()

        val thumbnailVttUrl = sources.tracks.orEmpty()
            .firstOrNull { it.kind.equals("thumbnails", ignoreCase = true) }
            ?.file
            ?.takeIf { it.isNotBlank() }

        val subtitleTracks = sources.tracks.orEmpty().mapNotNull { track ->
            val url = track.file ?: return@mapNotNull null
            if (track.kind.equals("thumbnails", ignoreCase = true)) return@mapNotNull null
            Track(url = url, lang = track.label ?: "English")
        }

        val audioBadge = when {
            isDub -> "[Dub]"
            subtitleTracks.isNotEmpty() -> "[Soft Sub]"
            else -> "[Sub]"
        }

        val proxiedUrl = streamProxy.relay(fileUrl, "$MEGAPLAY/")
        val thumbData = thumbnailVttUrl?.let { "$THUMBNAILS_PREFIX$it" }.orEmpty()

        return runCatching {
            playlistUtils.extractFromHls(
                playlistUrl = proxiedUrl,
                referer = "$MEGAPLAY/",
                masterHeaders = embedHeaders,
                videoHeaders = embedHeaders,
                videoNameGen = { quality -> "$quality $audioBadge" },
                subtitleList = subtitleTracks,
            ).map { video ->
                if (thumbData.isNotEmpty()) video.copy(internalData = thumbData) else video
            }
        }.getOrElse {
            listOf(
                Video(
                    videoUrl = proxiedUrl,
                    videoTitle = "Auto $audioBadge",
                    headers = embedHeaders,
                    subtitleTracks = subtitleTracks,
                    internalData = thumbData,
                ),
            )
        }
    }

    private fun fetchStreamId(embedUrl: String): String? = runCatching {
        client.newCall(GET(embedUrl, pageHeaders)).execute().use { response ->
            if (!response.isSuccessful) return@use null
            STREAM_ID_REGEX.find(response.peekBody(PEEK_BYTES).string())?.groupValues?.get(1)
        }
    }.getOrNull()

    private fun fetchSources(streamId: String, embedUrl: String): MegaPlaySourcesDto? {
        val apiHeaders = Headers.Builder()
            .add("User-Agent", USER_AGENT)
            .add("Referer", embedUrl)
            .add("X-Requested-With", "XMLHttpRequest")
            .add("Accept", "application/json, text/javascript, */*; q=0.01")
            .build()

        val urls = listOf(
            "$MEGAPLAY/stream/getSources?id=$streamId",
            "$MEGAPLAY/stream/getSourcesNew?id=$streamId",
        )
        for (url in urls) {
            val dto = runCatching {
                client.newCall(GET(url, apiHeaders)).execute().use { response ->
                    if (!response.isSuccessful) return@use null
                    response.parseAs<MegaPlaySourcesDto>()
                }
            }.getOrNull()
            if (dto != null && (!dto.sources?.file.isNullOrBlank() || !dto.enc.isNullOrBlank())) {
                return dto
            }
        }
        return null
    }

    private fun resolveFileUrl(sources: MegaPlaySourcesDto): String? {
        sources.sources?.file?.takeIf { it.isNotBlank() }?.let { return it }
        val enc = sources.enc?.takeIf { it.isNotBlank() } ?: return null
        return decryptFileUrl(enc)
    }

    private fun decryptFileUrl(enc: String): String? {
        decryptOnce(enc, keyMaterial, ivMaterial)?.let { return it }
        // MegaPlay rotates the pair occasionally; the player script carries the
        // current literals as the `trustAesKey`/`trustAesIv` fallbacks, so
        // re-read them and retry once before giving up.
        refreshKeyMaterial()
        return decryptOnce(enc, keyMaterial, ivMaterial)
    }

    private fun decryptOnce(enc: String, key: ByteArray, iv: ByteArray): String? = runCatching {
        val clean = enc.replace('-', '+').replace('_', '/')
        val pad = (4 - (clean.length % 4)) % 4
        val padded = clean + "=".repeat(pad)
        val data = Base64.decode(
            padded,
            Base64.DEFAULT or Base64.NO_WRAP,
        )
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.DECRYPT_MODE,
            SecretKeySpec(key, "AES"),
            IvParameterSpec(iv),
        )
        val plain = String(cipher.doFinal(data), Charsets.UTF_8)
        plain.parseAs<MegaPlayFileDto>().file?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /** Re-reads the literals from `lib/newclient.min.js`, keeping the current pair on failure. */
    private fun refreshKeyMaterial() = runCatching {
        val js = client.newCall(GET("$MEGAPLAY/lib/newclient.min.js", pageHeaders)).execute()
            .use { it.body.string() }
        KEY_REGEX.find(js)?.literal(1)?.takeIf { it.isNotBlank() }?.let {
            keyMaterial = it.toByteArray(Charsets.UTF_8).copyOf(32)
        }
        IV_REGEX.find(js)?.literal(1)?.let { literal ->
            val bytes = literal.toByteArray(Charsets.UTF_8)
            if (bytes.size == 16) ivMaterial = bytes
        }
    }.let { }

    /** The literal is in group 1 for double quotes, group 2 for single quotes. */
    private fun MatchResult.literal(group: Int): String = groupValues[group].ifEmpty { groupValues[group + 1] }

    @Volatile
    private var keyMaterial: ByteArray = DEFAULT_KEY

    @Volatile
    private var ivMaterial: ByteArray = DEFAULT_IV

    private val pageHeaders: Headers by lazy {
        Headers.Builder()
            .add("User-Agent", USER_AGENT)
            .add("Referer", "$SITE_ORIGIN/")
            .build()
    }

    private val embedHeaders: Headers by lazy {
        Headers.Builder()
            .add("User-Agent", USER_AGENT)
            .add("Referer", "$MEGAPLAY/")
            .build()
    }

    companion object {
        const val THUMBNAILS_PREFIX = "megaplay_thumbs::"
        const val MEGAPLAY = "https://megaplay.buzz"
        const val SITE_ORIGIN = "https://anilight.live"

        const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        const val PEEK_BYTES = 64L * 1024L

        val STREAM_ID_REGEX = Regex("""data-id=["']([^"']+)["']""")

        /** `new TextEncoder().encode("i?LMTAx0Q6,:}50U")` zero-padded to 32 bytes. */
        val DEFAULT_KEY: ByteArray = "i?LMTAx0Q6,:}50U".toByteArray(Charsets.UTF_8).copyOf(32)

        /** `new TextEncoder().encode("W0;27ToaUpl_P%'c")` */
        val DEFAULT_IV: ByteArray = "W0;27ToaUpl_P%'c".toByteArray(Charsets.UTF_8)

        /** `e.pick(["trustAesKey","TRUST_AES_KEY"],"<literal>")` in newclient.min.js. */
        val KEY_REGEX = Regex("""\[\s*["']trustAesKey["']\s*,\s*["']TRUST_AES_KEY["']\s*\]\s*,\s*(?:"([^"]*)"|'([^']*)')""")

        /** `e.pick(["trustAesIv","TRUST_AES_IV"],"<literal>")` in newclient.min.js. */
        val IV_REGEX = Regex("""\[\s*["']trustAesIv["']\s*,\s*["']TRUST_AES_IV["']\s*\]\s*,\s*(?:"([^"]*)"|'([^']*)')""")
    }
}

@Serializable
data class MegaPlaySourcesDto(
    val sources: MegaPlayFileDto? = null,
    val tracks: List<MegaPlayTrackDto>? = null,
    val enc: String? = null,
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
    val default: Boolean? = null,
)
