package eu.kanade.tachiyomi.animeextension.en.anihosts

import android.util.Base64
import eu.kanade.tachiyomi.animesource.model.ChapterType
import eu.kanade.tachiyomi.animesource.model.TimeStamp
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
 * Self-contained resolver for `https://megaplay.buzz/stream/mal/<owner>/<ep>/<sub|dub>`
 * embeds (AniHosts' "Megaplay" server). No UniversalExtractor dependency.
 */
class MegaPlayExtractor(
    private val client: OkHttpClient,
    private val playlistUtils: PlaylistUtils,
    private val siteOrigin: String,
) {

    fun videosFromEmbed(embedUrl: String, audioLabel: String): List<Video> {
        val streamId = fetchStreamId(embedUrl) ?: return emptyList()
        val sources = fetchSources(streamId, embedUrl) ?: return emptyList()
        val fileUrl = resolveFileUrl(sources) ?: return emptyList()

        val subtitleTracks = sources.tracks.orEmpty().mapNotNull { track ->
            val url = track.file?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            if (track.kind.equals("thumbnails", ignoreCase = true)) return@mapNotNull null
            Track(url = url, lang = track.label ?: "English")
        }

        val timestamps = buildList {
            sources.intro?.let { r ->
                val s = r.start
                val e = r.end
                if (s != null && e != null && e > s) {
                    add(TimeStamp(s, e, "Opening", ChapterType.Opening))
                }
            }
            sources.outro?.let { r ->
                val s = r.start
                val e = r.end
                if (s != null && e != null && e > s) {
                    add(TimeStamp(s, e, "Ending", ChapterType.Ending))
                }
            }
        }

        val audioTracks = listOf(Track(fileUrl, audioLabel))

        return runCatching {
            playlistUtils.extractFromHls(
                playlistUrl = fileUrl,
                referer = "$MEGAPLAY/",
                masterHeadersGen = { _, _ -> embedHeaders },
                videoHeadersGen = { _, _, _ -> embedHeaders },
                videoNameGen = { quality -> "$audioLabel - $quality" },
                subtitleList = subtitleTracks,
            ).map { video ->
                video.copy(
                    audioTracks = audioTracks,
                    timestamps = timestamps,
                )
            }.ifEmpty {
                listOf(
                    Video(
                        videoUrl = fileUrl,
                        videoTitle = "$audioLabel - Auto",
                        headers = embedHeaders,
                        subtitleTracks = subtitleTracks,
                        audioTracks = audioTracks,
                        timestamps = timestamps,
                    ),
                )
            }
        }.getOrElse {
            listOf(
                Video(
                    videoUrl = fileUrl,
                    videoTitle = "$audioLabel - Auto",
                    headers = embedHeaders,
                    subtitleTracks = subtitleTracks,
                    audioTracks = audioTracks,
                    timestamps = timestamps,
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
        refreshKeyMaterial()
        return decryptOnce(enc, keyMaterial, ivMaterial)
    }

    private fun decryptOnce(enc: String, key: ByteArray, iv: ByteArray): String? = runCatching {
        val clean = enc.replace('-', '+').replace('_', '/')
        val pad = (4 - (clean.length % 4)) % 4
        val padded = clean + "=".repeat(pad)
        val data = Base64.decode(padded, Base64.DEFAULT or Base64.NO_WRAP)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val plain = String(cipher.doFinal(data), Charsets.UTF_8)
        plain.parseAs<MegaPlayFileDto>().file?.takeIf { it.isNotBlank() }
    }.getOrNull()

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
    }

    private fun MatchResult.literal(group: Int): String = groupValues[group].ifEmpty { groupValues[group + 1] }

    @Volatile
    private var keyMaterial: ByteArray = DEFAULT_KEY

    @Volatile
    private var ivMaterial: ByteArray = DEFAULT_IV

    private val pageHeaders: Headers by lazy {
        Headers.Builder()
            .add("User-Agent", USER_AGENT)
            .add("Referer", "$siteOrigin/")
            .build()
    }

    private val embedHeaders: Headers by lazy {
        Headers.Builder()
            .add("User-Agent", USER_AGENT)
            .add("Referer", "$MEGAPLAY/")
            .build()
    }

    companion object {
        const val MEGAPLAY = "https://megaplay.buzz"
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val PEEK_BYTES = 64L * 1024L

        private val STREAM_ID_REGEX = Regex("""data-id=["']([^"']+)["']""")
        private val DEFAULT_KEY: ByteArray = "i?LMTAx0Q6,:}50U".toByteArray(Charsets.UTF_8).copyOf(32)
        private val DEFAULT_IV: ByteArray = "W0;27ToaUpl_P%'c".toByteArray(Charsets.UTF_8)
        private val KEY_REGEX = Regex("""\[\s*["']trustAesKey["']\s*,\s*["']TRUST_AES_KEY["']\s*\]\s*,\s*(?:"([^"]*)"|'([^']*)')""")
        private val IV_REGEX = Regex("""\[\s*["']trustAesIv["']\s*,\s*["']TRUST_AES_IV["']\s*\]\s*,\s*(?:"([^"]*)"|'([^']*)')""")
    }
}

@Serializable
data class MegaPlaySourcesDto(
    val sources: MegaPlayFileDto? = null,
    val tracks: List<MegaPlayTrackDto>? = null,
    val enc: String? = null,
    val intro: MegaPlayRangeDto? = null,
    val outro: MegaPlayRangeDto? = null,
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

@Serializable
data class MegaPlayRangeDto(
    val start: Double? = null,
    val end: Double? = null,
)
