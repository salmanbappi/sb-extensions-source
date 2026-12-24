package eu.kanade.tachiyomi.animeextension.en.anisnatch

import android.util.Base64
import androidx.preference.PreferenceScreen
import aniyomi.lib.m3u8server.M3u8Integration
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
import eu.kanade.tachiyomi.network.POST
import keiyoushi.annotation.Source
import keiyoushi.network.rateLimit
import keiyoushi.source.AniSource
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.addListPreference
import keiyoushi.utils.addSetPreference
import keiyoushi.utils.addSwitchPreference
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import uy.kohesive.injekt.injectLazy
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.UUID
import java.util.zip.GZIPInputStream
import kotlin.time.Duration.Companion.seconds

@Source
abstract class AniSnatch :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = rateLimit(permits = 1, period = 1.seconds)

    // Several AniSnatch CDNs gzip playlists; the local M3U8 proxy expects plain text.
    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .set("User-Agent", BROWSER_USER_AGENT)
        .set("Accept-Language", "en-US,en;q=0.9")
        .set("Accept-Encoding", "identity")

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    @Volatile
    private var rateLimitUntilMs: Long = 0L

    private val gateMutex = Mutex()

    @Volatile
    private var lastGateVerifiedAt: Long = 0L

    // ─── Dynamic Crypto Config ───────────────────────────────────────────────

    private var smcAlphabet: String? = null
    private var markerBytes: ByteArray? = null
    private var snatchToken: String? = null

    private fun ensureSnatchToken(): String? {
        if (snatchToken != null) return snatchToken
        synchronized(this) {
            if (snatchToken != null) return snatchToken
            val initData = apiPost("api/init", mapOf("token" to ""))
            snatchToken = initData?.get("token")?.jsonPrimitive?.content
            return snatchToken
        }
    }

    private fun ensureConfig() {
        if (smcAlphabet != null && markerBytes != null) return
        synchronized(this) {
            if (smcAlphabet != null && markerBytes != null) return
            try {
                val request = okhttp3.Request.Builder()
                    .url(baseUrl)
                    .headers(headers)
                    .build()
                val response = client.newCall(request).execute()
                val html = response.body.string()

                val tokenMatch = Regex("""<meta name="token" content="([^"]+)">""").find(html)
                val token = tokenMatch?.groupValues?.get(1) ?: return

                val configTokenMatch = Regex("""configToken\s*=\s*'([^']+)'""").find(html)
                val configToken = configTokenMatch?.groupValues?.get(1) ?: return

                val versionMatch = Regex("""version\s*=\s*'([^']+)'""").find(html)
                val version = versionMatch?.groupValues?.get(1) ?: return

                val serverTimeMatch = Regex("""serverTime\s*=\s*(\d+)""").find(html)
                val serverTime = serverTimeMatch?.groupValues?.get(1) ?: return

                val tBytes = Base64.decode(configToken, Base64.DEFAULT)
                val xorKey = (token + version + serverTime).toByteArray(Charsets.UTF_8)

                val decrypted = ByteArray(tBytes.size) { i ->
                    (tBytes[i].toInt() xor xorKey[i % xorKey.size].toInt()).toByte()
                }

                val jsonObj = json.parseToJsonElement(String(decrypted, Charsets.UTF_8)).jsonObject
                smcAlphabet = jsonObj["key"]?.jsonPrimitive?.content
                val markArr = jsonObj["mark"]?.jsonArray
                if (markArr != null) {
                    markerBytes = ByteArray(markArr.size) { idx ->
                        markArr[idx].jsonPrimitive.content.toInt().toByte()
                    }
                }
            } catch (_: Exception) {}
        }
    }

    companion object {
        // Filter data — cached in companion object per skill rules
        val GENRES = listOf(
            Pair("All", ""),
            Pair("Action", "0"),
            Pair("Adult Cast", "1"),
            Pair("Adventure", "2"),
            Pair("Anthropomorphic", "3"),
            Pair("Avant Garde", "4"),
            Pair("Award Winning", "5"),
            Pair("Boys Love", "6"),
            Pair("CGDCT", "7"),
            Pair("Childcare", "8"),
            Pair("Combat Sports", "9"),
            Pair("Comedy", "10"),
            Pair("Crossdressing", "11"),
            Pair("Delinquents", "12"),
            Pair("Detective", "13"),
            Pair("Drama", "14"),
            Pair("Ecchi", "15"),
            Pair("Educational", "16"),
            Pair("Erotica", "17"),
            Pair("Fantasy", "18"),
            Pair("Gag Humor", "19"),
            Pair("Girls Love", "20"),
            Pair("Gore", "21"),
            Pair("Gourmet", "22"),
            Pair("Harem", "23"),
            Pair("Hentai", "24"),
            Pair("High Stakes Game", "25"),
            Pair("Historical", "26"),
            Pair("Horror", "27"),
            Pair("Idols (Female)", "28"),
            Pair("Idols (Male)", "29"),
            Pair("Isekai", "30"),
            Pair("Iyashikei", "31"),
            Pair("Josei", "32"),
            Pair("Kids", "33"),
            Pair("Love Polygon", "34"),
            Pair("Love Status Quo", "35"),
            Pair("Magical Sex Shift", "36"),
            Pair("Mahou Shoujo", "37"),
            Pair("Martial Arts", "38"),
            Pair("Mecha", "39"),
            Pair("Medical", "40"),
            Pair("Military", "41"),
            Pair("Music", "42"),
            Pair("Mystery", "43"),
            Pair("Mythology", "44"),
            Pair("Organized Crime", "45"),
            Pair("Otaku Culture", "46"),
            Pair("Parody", "47"),
            Pair("Performing Arts", "48"),
            Pair("Pets", "49"),
            Pair("Psychological", "50"),
            Pair("Racing", "51"),
            Pair("Reincarnation", "52"),
            Pair("Reverse Harem", "53"),
            Pair("Romance", "54"),
            Pair("Samurai", "55"),
            Pair("School", "56"),
            Pair("Sci-Fi", "57"),
            Pair("Seinen", "58"),
            Pair("Shoujo", "59"),
            Pair("Shounen", "60"),
            Pair("Showbiz", "61"),
            Pair("Slice of Life", "62"),
            Pair("Space", "63"),
            Pair("Sports", "64"),
            Pair("Strategy Game", "65"),
            Pair("Super Power", "66"),
            Pair("Supernatural", "67"),
            Pair("Survival", "68"),
            Pair("Suspense", "69"),
            Pair("Team Sports", "70"),
            Pair("Time Travel", "71"),
            Pair("Urban Fantasy", "72"),
            Pair("Vampire", "73"),
            Pair("Video Game", "74"),
            Pair("Villainess", "75"),
            Pair("Visual Arts", "76"),
            Pair("Workplace", "77"),
        )

        val TYPES = listOf(
            Pair("All", ""),
            Pair("Movie", "1"),
            Pair("TV", "2"),
            Pair("OVA", "3"),
            Pair("ONA", "4"),
            Pair("Special", "5"),
            Pair("Music", "6"),
        )

        val STATUS = listOf(
            Pair("All", ""),
            Pair("Finished Airing", "1"),
            Pair("Currently Airing", "2"),
            Pair("Not yet aired", "3"),
        )

        val SORT = listOf(
            Pair("Default", "default"),
            Pair("Recently Added", "recently"),
            Pair("Score", "score"),
            Pair("Name A-Z", "a-z"),
            Pair("Newest", "newest"),
            Pair("Oldest", "oldest"),
            Pair("Popularity", "popularity"),
        )

        val RATED = listOf(
            Pair("All", ""),
            Pair("G", "1"),
            Pair("PG", "2"),
            Pair("PG-13", "3"),
            Pair("R", "4"),
            Pair("R+", "5"),
            Pair("Rx", "6"),
        )

        val LANGUAGE = listOf(
            Pair("All", ""),
            Pair("SUB", "1"),
            Pair("DUB", "2"),
        )

        private const val MEGAPLAY_AES_KEY = "i?LMTAx0Q6,:}50U"
        private const val MEGAPLAY_AES_IV = "W0;27ToaUpl_P%'c"

        private const val BROWSER_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Mobile Safari/537.36"
        private const val BROWSER_LANGUAGE = "en-US"
        private const val BROWSER_TIMEZONE = "Asia/Dhaka"

        // Fingerprint reported by the site's session.js browser check. Refresh it if verification starts failing.
        private const val BROWSER_SNATCH_JSON = """{"0c12151e181a1d6b":null,"65bca0e9568ba0b7":"Google Inc.","3c689e2f8a3ba77c":"latn","5455a210c26bb6c3":null,"8726f164dbd60962":0,"ea17b42c7e774370":412,"b50156f710adfb63":"function","fea10bc318b855dd":["en-US","en"],"f544fd446262fd47":"en-US","222abcaed7b303b4":"undefined","77a12e4904794dfb":"undefined","693d10eb4be299a5":5,"8f1f62ef88b0279a":"undefined","309d5a8100f7241d":false,"00311abe2c67ad43":true,"f5029548a2d47758":"undefined","3799b4e9e8fa8692":"0cac9fd54f46ff44","c1e2fae0347d7920":"6aa682ee0f7f1887","a4b03000eedb2e51":"Linux armv81","1a75a114fee0d3f2":915,"1a01a3128e3296c2":8,"7ac519bb228a3f6f":"undefined","26b9229bff139de5":"fde6462a","598cbb73843ecd54":"html","36a9f9e5617fa2d4":2400,"7bf86e8eb59df2aa":false,"af483438b566fb09":null,"3f62774ec84c4bfc":null,"1fbc2166e31e1d5d":2.625,"a565dd912b3f542f":1080,"7f6f2c8a411fcbfc":"object","5d9cf3b10e6e445e":"2a2fb843","3d65f8fb4ad47cc8":2400,"3ee88196b860b0a9":null,"6aa682ee0f7f1887":412,"a19043902ee43d96":true,"a51aef48a061a9cb":"ba09d1cb9cb8a11a","07b92325c86ea417":false,"f0af6dfbe41b37e1":"undefined","753cb27a9dc88d86":"Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/121.0.0.0 Mobile Safari/537.36","69f6fd2975910d51":"c3c35e0f","5856ae21ca09be77":"gregory","86555bba33cdbf92":"440317af","306181dafeffcf64":"function","9dce2c1a4672fbf9":false,"336f40f5e2c85fd1":1080,"e385f6498bb8cfd1":24,"0e51aa80868e1b70":false,"8f26e5b3cfea0ccb":null,"10deed2cd78f6d63":null,"eac3fb3110a7bfe7":null,"58e08ad3da2a8ff0":"7ac519bb228a3f6f","0f663ee844d68d88":"Asia/Dhaka","3e332da5cc7c64ba":"00a6c6ad","665cbf89e021b3a3":null,"7d588538e23d37bd":8,"3d917442f77de2d9":"visible","98ae21240c91afa1":"fea10bc318b855dd","b796a40b40746afa":24,"40e00a85f1e59be0":null,"a2e758865e4fff90":915,"7fdb3d832cfcfaef":"ad3a5829","c8414d255ff9f72a":"undefined","5ce044c4968c54f4":"Netscape","593a16419b06eeb7":"56fd2ea0","02614a33796a4e8f":"portrait-primary","18400398aaf15277":"396c7e6b","8e232016d61801f2":"undefined","ba09d1cb9cb8a11a":"undefined","c7c08ec4aed5a7e5":"Mozilla","0cac9fd54f46ff44":"object","de02a3cfdd41bfdd":false,"e0e313fa7e9e7578":"object","f8b502bb95437cb9":null,"555980741d7f36f8":412,"a17b1808754587a8":null,"1c0e225bfd07b53e":"undefined","96b7cc7770528104":"undefined","ae5c63b58954e8b5":null,"0783771562e0ac2e":null,"6c1c2599d9fa37cc":["en-US","en"],"8e6cc17562e8cc50":"undefined","7126f3f4fe9691a9":"undefined","session":"OuJgO4KcGffdKBgfMQg_XqpKIaXOPSob6bPwpbxXMFlV0iKs0Kk0kdWfJYl4YbRXjsBeEiALHTguTQVuDC1C4ZAx1ulhgA4JbtIq2MtgR4uiEdBMq4-IRq_aK-7siQrxBcFcxVvjgmdHRCEF7HA2T5beuxsdk1hymsrP4jogJdDxaW_7Qt8Tb_GgDQxpskVUr5CWOu7m6IQV8X8ME6yTJo-M-B62Dl8INA18jg9iqgr1_RcLliJyb0Pt5i8NrrI_BNH7Ud-EiH6FGf2ztYZ79Af4qLbv-bhB5Yq4vAYbt6OtCs_xJuEfoclYMoLK8Mh1Qm3iGZA6KwvwGmCfWFOFlLLVsc6wMYDA39lrCFoQD4dZQA8BDzdwZ-He05W8CIOahwLydKIGlhJgWqY_MBsYefWl1Sh2FTuPgnTejNU-o2DB-BEaoBt1TmpPcXNEVbgqJXTqkOVXdLsNLhKZ2mQhK9rdphy1k2yeo92NMBpGaBmtzFcyq1Gz_XpGcwZkQXdaGtoH1gp_euRPmiEGgv_YOakDWqwRibSc-mq9hS3ea-Sb0Q4wf_F1vmzvUFXZWCK24-nBVJmqE3eNWNSKrByV-bFtm3ODNS79Ddj-et-2CGWImza-ZO4yycpwN2z1WaXdPRfXBjkmjwbof8Y99g2QTsddgjPER3ql5jOaVvUHKG0D4-Da35E9F0FcpjYwBfBQ"}"""

        // Icons used by the site's image CAPTCHA, keyed by the first 16 hex chars of their SVG SHA-256.
        private val CAPTCHA_ICON_HASHES = mapOf(
            "9d03c54388a04657" to "Dinosaur",
            "5f9730ff83c28414" to "Star",
            "57e9d56f9d40093e" to "Zebra",
            "fa757cc41f54fe44" to "Coffee",
            "ec0f0f50602344d1" to "Burger",
            "87e1a863d5550d89" to "Pizza",
            "cf1d5b03908cffea" to "Camera",
            "c855f9b84ea908fa" to "Apple",
            "4ca0b6e6165bd50d" to "Lollipop",
            "0ec33060fb56ecd0" to "Banana",
            "36d0a7baac7261d0" to "Key",
            "570d6e0ebf76c0d4" to "Red Heart",
            "e06677024eba73aa" to "Bell",
            "844f036c2768da1f" to "Ball",
            "cb1527f206325827" to "Fish",
        )

        val SERVERS = listOf(
            "AniVibe",
            "SnatchCDN",
            "Vidplay",
            "Vidwish",
            "Megaplay",
            "AniYT",
            "Pika",
            "OkCDN",
            "Ani4",
            "MyCloud",
            "AniAra",
            "StreamHG",
            "OtakuVid",
            "Swift",
            "Onsen",
            "FlixCloud",
        )

        // Preference keys
        const val PREF_QUALITY_KEY = "pref_quality"
        const val PREF_QUALITY_DEFAULT = "1080"
        const val PREF_SERVER_KEY = "pref_server"
        const val PREF_SERVER_DEFAULT = "AniVibe"
        const val PREF_TYPE_KEY = "pref_type"
        const val PREF_TYPE_DEFAULT = "sub"
        const val PREF_EXCLUDE_SERVERS_KEY = "pref_exclude_servers"
        const val PREF_EXCLUDE_TYPE_KEY = "pref_exclude_type"
        const val PREF_SHOW_THUMBNAILS_KEY = "pref_show_thumbnails"
    }

    private fun decryptEncPayload(enc: String): String {
        if (enc.isBlank()) return ""
        return try {
            val raw = Base64.decode(enc, Base64.URL_SAFE or Base64.NO_WRAP)
            val keyBytes = ByteArray(32)
            val keySrc = MEGAPLAY_AES_KEY.toByteArray(Charsets.UTF_8)
            System.arraycopy(keySrc, 0, keyBytes, 0, minOf(keySrc.size, 32))
            val ivBytes = MEGAPLAY_AES_IV.toByteArray(Charsets.UTF_8).copyOf(16)
            val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(
                javax.crypto.Cipher.DECRYPT_MODE,
                javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
                javax.crypto.spec.IvParameterSpec(ivBytes),
            )
            val plain = cipher.doFinal(raw).toString(Charsets.UTF_8)
            val plainObj = json.parseToJsonElement(plain).jsonObject
            plainObj["file"]?.jsonPrimitive?.content ?: ""
        } catch (_: Exception) {
            ""
        }
    }

    // ─── SMC Cipher ───────────────────────────────────────────────────────────

    private fun smcShift(input: String, enc: Boolean, passes: Int): String {
        ensureConfig()
        val alphabet = smcAlphabet ?: return input
        val smcLen = alphabet.length
        var result = input
        repeat(passes) {
            val sb = StringBuilder(result.length)
            for (ch in result) {
                val pos = alphabet.indexOf(ch)
                if (pos == -1) {
                    sb.append(ch)
                } else {
                    val newPos = if (enc) (pos + 5) % smcLen else (pos - 5 + smcLen) % smcLen
                    sb.append(alphabet[newPos])
                }
            }
            result = sb.reverse().toString()
        }
        return result
    }

    /** Encode a string: base64 → hex → SMC encrypt until marker present in result */
    private fun str2enc(input: String): String {
        val hexStr = Base64.encodeToString(input.toByteArray(), Base64.NO_WRAP).bin2hex()
        // Try passes 1..10 for first encryption
        val f1 = (System.currentTimeMillis() % 10 + 1).toInt()
        val smc1 = smcShift(hexStr, enc = true, passes = f1)
        val combined = "${smc1}strSMCconvert$f1"
        // Find minimum passes such that result does NOT contain "strSMCconv" (strUNIQconvert enc mode)
        for (v in 1..10) {
            val h = smcShift(combined, enc = true, passes = v)
            if (!h.contains("strSMCconv")) return h
        }
        return smcShift(combined, enc = true, passes = 1)
    }

    private fun String.bin2hex(): String {
        val sb = StringBuilder()
        for (ch in this) sb.append(ch.code.toString(16).padStart(2, '0'))
        return sb.toString()
    }

    private fun str2aci(token: String): String = token.sumOf { it.code }.toString()

    private fun accurateTime(): Long = System.currentTimeMillis() / 1000L + 60L

    private fun buildPayload(json: String): Pair<String, String> {
        val encoded = str2enc(json)
        val chunks = encoded.chunked(25)

        // Pair original index with chunk, then shuffle them
        val items = chunks.mapIndexed { idx, chunk -> idx to chunk }.shuffled()

        val timeFuture = accurateTime() + 500
        val tokenStr = str2enc(timeFuture.toString())
        val authenticator = str2aci(tokenStr)

        val payload = buildJsonObject {
            put("data", JsonArray(items.map { JsonPrimitive(it.second) }))
            put("key", JsonArray(items.map { JsonPrimitive(it.first) }))
            put("token", JsonPrimitive(tokenStr))
            put("authenticator", JsonPrimitive(authenticator))
        }
        return Pair(payload.toString(), authenticator)
    }

    /** Decrypt the binary API response using XOR + gzip */
    private fun decryptResponse(bytes: ByteArray, authenticator: String): ByteArray? {
        ensureConfig()
        val marker = markerBytes ?: return null
        var markerIdx = -1
        outer@ for (i in 0..bytes.size - marker.size) {
            for (j in marker.indices) {
                if (bytes[i + j] != marker[j]) continue@outer
            }
            markerIdx = i
            break
        }
        if (markerIdx == -1) return null

        val encrypted = bytes.copyOfRange(markerIdx + marker.size, bytes.size)
        val keyBytes = authenticator.toByteArray()
        val decrypted = ByteArray(encrypted.size) { i ->
            (encrypted[i].toInt() xor keyBytes[i % keyBytes.size].toInt()).toByte()
        }
        return GZIPInputStream(ByteArrayInputStream(decrypted)).readBytes()
    }

    /** Execute a POST request to an api endpoint and return parsed JSON */
    private fun apiPost(endpoint: String, body: Map<String, Any>, isRetry: Boolean = false): JsonObject? {
        ensureConfig()
        val jsonBody = buildJsonObject {
            for ((k, v) in body) {
                when (v) {
                    is String -> put(k, v)
                    is Int -> put(k, v)
                    is Long -> put(k, v)
                }
            }
        }.toString()

        val (payloadJson, authenticator) = buildPayload(jsonBody)
        val timestamp = accurateTime()
        val url = "$baseUrl/$endpoint/$timestamp"

        val requestHeaders = headers.newBuilder()
            .set("Content-Type", "application/json")
            .set("Accept", "*/*")
            .set("Referer", "$baseUrl/")
            .build()
        val requestBody = payloadJson.toRequestBody("application/json".toMediaType())
        val request = POST(url, requestHeaders, requestBody)

        return try {
            val response = client.newCall(request).execute()
            val bytes = response.body.bytes()
            val decrypted = decryptResponse(bytes, authenticator)
            if (decrypted == null) {
                if (!isRetry) {
                    synchronized(this) {
                        smcAlphabet = null
                        markerBytes = null
                    }
                    return apiPost(endpoint, body, isRetry = true)
                }
                return null
            }
            val jsonObj = json.parseToJsonElement(String(decrypted, Charsets.UTF_8)).jsonObject
            val success = jsonObj["success"]?.jsonPrimitive?.booleanOrNull ?: true
            val msg = jsonObj["message"]?.jsonPrimitive?.content ?: ""
            if (!success && msg.contains("Session expired", ignoreCase = true) && !isRetry) {
                synchronized(this) {
                    snatchToken = null
                }
                ensureSnatchToken()
                val newBody = body.toMutableMap()
                if (newBody.containsKey("token")) {
                    newBody["token"] = snatchToken ?: ""
                }
                return apiPost(endpoint, newBody, isRetry = true)
            }
            jsonObj
        } catch (e: Exception) {
            if (!isRetry) {
                synchronized(this) {
                    smcAlphabet = null
                    markerBytes = null
                }
                return apiPost(endpoint, body, isRetry = true)
            }
            null
        }
    }

    // ─── Anime mapping ────────────────────────────────────────────────────────

    private fun JsonObject.toSAnime(): SAnime {
        val id = this["id"]?.jsonPrimitive?.content ?: ""
        val title = this["title_en"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: this["title"]?.jsonPrimitive?.content ?: "Unknown"
        val picture = this["picture"]?.jsonPrimitive?.content ?: ""
        return SAnime.create().apply {
            url = id
            this.title = title
            thumbnail_url = picture
        }
    }

    // ─── Browse ───────────────────────────────────────────────────────────────

    override suspend fun getPopularAnime(page: Int): AnimesPage {
        val data = apiPost("api/home", emptyMap()) ?: return AnimesPage(emptyList(), false)
        val trending = data["trending"] as? JsonArray ?: return AnimesPage(emptyList(), false)
        val animes = trending.mapNotNull { (it as? JsonObject)?.toSAnime() }
        return AnimesPage(animes, false)
    }

    override suspend fun getLatestUpdates(page: Int): AnimesPage {
        val data = apiPost("api/home", emptyMap()) ?: return AnimesPage(emptyList(), false)
        val airing = data["airing"] as? JsonArray ?: return AnimesPage(emptyList(), false)
        val animes = airing.mapNotNull { (it as? JsonObject)?.toSAnime() }
        return AnimesPage(animes, false)
    }

    // ─── Search & Filter ──────────────────────────────────────────────────────

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage {
        return if (query.isNotBlank()) {
            // Text search via api/search
            val data = apiPost("api/search", mapOf("keyword" to query, "page" to page)) ?: return AnimesPage(emptyList(), false)
            val animeArr = (data["data"] as? JsonObject)?.get("anime") as? JsonArray ?: return AnimesPage(emptyList(), false)
            val totalPages = data["totalPages"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1
            AnimesPage(animeArr.mapNotNull { (it as? JsonObject)?.toSAnime() }, page < totalPages)
        } else {
            // Filter search via api/filter
            val genre = filters.filterIsInstance<GenreFilter>().firstOrNull()?.getSelectedValue() ?: ""
            val type = filters.filterIsInstance<TypeFilter>().firstOrNull()?.getSelectedValue() ?: ""
            val status = filters.filterIsInstance<StatusFilter>().firstOrNull()?.getSelectedValue() ?: ""
            val sort = filters.filterIsInstance<SortFilter>().firstOrNull()?.getSelectedValue() ?: "default"
            val rated = filters.filterIsInstance<RatedFilter>().firstOrNull()?.getSelectedValue() ?: ""
            val language = filters.filterIsInstance<LanguageFilter>().firstOrNull()?.getSelectedValue() ?: ""

            val queryParts = mutableListOf("sort=$sort")
            if (genre.isNotBlank()) queryParts.add("genresActive=$genre")
            if (type.isNotBlank()) queryParts.add("type=$type")
            if (status.isNotBlank()) queryParts.add("status=$status")
            if (rated.isNotBlank()) queryParts.add("rated=$rated")
            if (language.isNotBlank()) queryParts.add("language=$language")
            val queryStr = queryParts.joinToString("&")

            val b64 = Base64.encodeToString(queryStr.toByteArray(), Base64.NO_WRAP).replace("=", "")
            val queryStrEncoded = b64.reversed()

            val data = apiPost("api/filter", mapOf("query" to queryStrEncoded, "page" to page)) ?: return AnimesPage(emptyList(), false)
            val animeArr = data["data"]?.jsonObject?.get("anime")?.jsonArray ?: return AnimesPage(emptyList(), false)
            val totalPages = data["totalPages"]?.jsonPrimitive?.content?.toIntOrNull() ?: 1
            AnimesPage(animeArr.map { it.jsonObject.toSAnime() }, page < totalPages)
        }
    }

    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        AnimeFilter.Header("Text search ignores filters below"),
        SortFilter(),
        GenreFilter(),
        TypeFilter(),
        StatusFilter(),
        RatedFilter(),
        LanguageFilter(),
    )

    override fun List<Video>.sortVideos(): List<Video> {
        val prefQuality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        val prefServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT
        val prefType = preferences.getString(PREF_TYPE_KEY, PREF_TYPE_DEFAULT) ?: PREF_TYPE_DEFAULT
        return sortedWith(
            compareByDescending<Video> { it.videoTitle.startsWith("$prefType - ", ignoreCase = true) }
                .thenByDescending { it.videoTitle.contains(prefServer, ignoreCase = true) }
                .thenByDescending { it.videoTitle.contains(prefQuality, ignoreCase = true) }
                .thenByDescending { it.resolution ?: 0 },
        )
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        screen.addListPreference(
            key = PREF_TYPE_KEY,
            title = "Preferred Type",
            default = PREF_TYPE_DEFAULT,
            summary = "%s",
            entries = listOf("Sub", "Dub", "Soft-Sub"),
            entryValues = listOf("sub", "dub", "soft-sub"),
        )
        screen.addListPreference(
            key = PREF_SERVER_KEY,
            title = "Preferred Server",
            default = PREF_SERVER_DEFAULT,
            summary = "%s",
            entries = SERVERS,
            entryValues = SERVERS,
        )
        screen.addListPreference(
            key = PREF_QUALITY_KEY,
            title = "Preferred Quality",
            default = PREF_QUALITY_DEFAULT,
            summary = "%s",
            entries = listOf("1080p", "720p", "480p", "360p"),
            entryValues = listOf("1080", "720", "480", "360"),
        )
        screen.addSetPreference(
            key = PREF_EXCLUDE_SERVERS_KEY,
            title = "Exclude Servers",
            summary = "Select servers to hide from the video list",
            entries = SERVERS,
            entryValues = SERVERS,
            default = emptySet(),
        )
        screen.addSetPreference(
            key = PREF_EXCLUDE_TYPE_KEY,
            title = "Exclude Types",
            summary = "Select audio/release types to hide",
            entries = listOf("SUB", "DUB", "SOFT-SUB"),
            entryValues = listOf("SUB", "DUB", "SOFT-SUB"),
            default = emptySet(),
        )
        screen.addSwitchPreference(
            key = PREF_SHOW_THUMBNAILS_KEY,
            title = "Show episode thumbnails",
            summary = "Fetch and display thumbnail images in the episode list.",
            default = true,
        )
    }

    // ─── Filter classes ───────────────────────────────────────────────────────

    private class SortFilter :
        AnimeFilter.Select<String>(
            "Sort By",
            SORT.map { it.first }.toTypedArray(),
        ) {
        fun getSelectedValue() = SORT[state].second
    }

    private class GenreFilter :
        AnimeFilter.Select<String>(
            "Genre",
            GENRES.map { it.first }.toTypedArray(),
        ) {
        fun getSelectedValue() = GENRES[state].second
    }

    private class TypeFilter :
        AnimeFilter.Select<String>(
            "Type",
            TYPES.map { it.first }.toTypedArray(),
        ) {
        fun getSelectedValue() = TYPES[state].second
    }

    private class StatusFilter :
        AnimeFilter.Select<String>(
            "Status",
            STATUS.map { it.first }.toTypedArray(),
        ) {
        fun getSelectedValue() = STATUS[state].second
    }

    private class RatedFilter :
        AnimeFilter.Select<String>(
            "Rating",
            RATED.map { it.first }.toTypedArray(),
        ) {
        fun getSelectedValue() = RATED[state].second
    }

    private class LanguageFilter :
        AnimeFilter.Select<String>(
            "Language",
            LANGUAGE.map { it.first }.toTypedArray(),
        ) {
        fun getSelectedValue() = LANGUAGE[state].second
    }

    // ─── Details & Episodes ───────────────────────────────────────────────────

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) return SAnimeUpdate(anime, episodes)
        val animeId = anime.url.toIntOrNull() ?: return SAnimeUpdate(anime, episodes)
        val data = apiPost("api/anime", mapOf("id" to animeId))
        val dataObj = data?.get("data") as? JsonObject
        val info = dataObj?.get("anime") as? JsonObject

        val updatedAnime = if (fetchDetails) parseAnimeDetails(anime, info) else anime
        val updatedEpisodes = if (fetchEpisodes) parseEpisodeList(animeId, dataObj, info) else episodes
        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    private fun parseAnimeDetails(anime: SAnime, info: JsonObject?): SAnime {
        if (info == null) return anime

        val title = info["title_en"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() }
            ?: info["title"]?.jsonPrimitive?.content ?: anime.title
        val picture = info["picture"]?.jsonPrimitive?.content ?: ""
        val synopsis = info["description"]?.jsonPrimitive?.content?.trim() ?: ""
        val genresRaw = info["genres"]?.jsonPrimitive?.content ?: ""
        val statusRaw = info["status"]?.jsonPrimitive?.content ?: ""
        val typeRaw = info["type"]?.jsonPrimitive?.content ?: ""
        val score = info["score"]?.jsonPrimitive?.content?.toDoubleOrNull()
        val studio = info["studios"]?.jsonPrimitive?.content
            ?: info["studio"]?.jsonPrimitive?.content ?: ""

        val animeStatus = when {
            statusRaw.contains("Currently Airing", ignoreCase = true) -> SAnime.ONGOING
            statusRaw.contains("Finished Airing", ignoreCase = true) -> SAnime.COMPLETED
            statusRaw.contains("Not yet aired", ignoreCase = true) -> SAnime.LICENSED
            else -> SAnime.UNKNOWN
        }

        val scoreStr = formatScore(score)
        val desc = buildString {
            if (scoreStr != null) {
                append(scoreStr)
                append("\n\n")
            }
            if (synopsis.isNotBlank()) append(synopsis)
            if (typeRaw.isNotBlank()) append("\nType: $typeRaw")
            if (statusRaw.isNotBlank()) append("\nStatus: $statusRaw")
            if (studio.isNotBlank()) append("\nStudio: $studio")
        }

        return SAnime.create().apply {
            url = anime.url
            this.title = title
            thumbnail_url = picture.ifBlank { anime.thumbnail_url }
            description = desc
            genre = genresRaw
            status = animeStatus
            author = studio.ifBlank { null }
        }
    }

    private fun formatScore(score: Double?): String? {
        if (score == null || score <= 0.0) return null
        val full = (score / 2).toInt().coerceIn(0, 5)
        return "${"★".repeat(full)}${"☆".repeat(5 - full)} ${"%.2f".format(score)}"
    }

    // ─── Episodes ─────────────────────────────────────────────────────────────

    private fun parseDate(dateStr: String): Long {
        for (pattern in listOf("yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd", "MMM dd, yyyy", "MMM d, yyyy")) {
            val date = runCatching {
                SimpleDateFormat(pattern, Locale.ENGLISH).parse(dateStr)?.time
            }.getOrNull()
            if (date != null) return date
        }
        return 0L
    }

    private fun parseEpisodeList(animeId: Int, dataObj: JsonObject?, info: JsonObject?): List<SEpisode> {
        val lastEp = info?.get("lastep")?.jsonPrimitive?.content?.toIntOrNull() ?: 0

        val showThumbnails = preferences.getBoolean(PREF_SHOW_THUMBNAILS_KEY, true)
        var listArray = dataObj?.get("list") as? JsonArray

        if (listArray == null || listArray.isEmpty()) {
            val token = ensureSnatchToken() ?: ""
            val epsData = apiPost("api/loadEPs", mapOf("id" to animeId, "token" to token))
            listArray = (epsData?.get("episodes") as? JsonArray) ?: (epsData?.get("list") as? JsonArray)
        }

        val episodes = if (listArray != null && listArray.isNotEmpty()) {
            listArray.mapNotNull { element ->
                val epObj = element as? JsonObject ?: return@mapNotNull null
                val epNum = epObj["number"]?.jsonPrimitive?.content?.toFloatOrNull() ?: return@mapNotNull null

                SEpisode.create().apply {
                    url = "$animeId|${epNum.toInt()}"
                    episode_number = epNum

                    val title = epObj["title"]?.jsonPrimitive?.content
                    name = if (!title.isNullOrBlank()) {
                        "Episode ${epNum.toInt()}: $title"
                    } else {
                        "Episode ${epNum.toInt()}"
                    }

                    val desc = epObj["description"]?.jsonPrimitive?.content
                    if (!desc.isNullOrBlank()) {
                        summary = desc
                    }

                    val img = epObj["image"]?.jsonPrimitive?.content
                    if (showThumbnails && !img.isNullOrBlank()) {
                        preview_url = img
                    }

                    val dateStr = epObj["airDate"]?.jsonPrimitive?.content
                    if (!dateStr.isNullOrBlank()) {
                        date_upload = parseDate(dateStr)
                    }

                    val subVal = epObj["sub"]?.jsonPrimitive
                    val dubVal = epObj["dub"]?.jsonPrimitive
                    val hasSub = subVal?.booleanOrNull ?: (subVal?.content?.toIntOrNull() ?: 0 > 0)
                    val hasDub = dubVal?.booleanOrNull ?: (dubVal?.content?.toIntOrNull() ?: 0 > 0)

                    scanlator = when {
                        hasSub && hasDub -> "Sub, Dub"
                        hasDub -> "Dub"
                        hasSub -> "Sub"
                        else -> null
                    }
                }
            }
        } else if (lastEp > 0) {
            (1..lastEp).map { ep ->
                SEpisode.create().apply {
                    url = "$animeId|$ep"
                    name = "Episode $ep"
                    episode_number = ep.toFloat()
                    scanlator = buildString {
                        val dub = info?.get("dub")?.jsonPrimitive?.content?.toIntOrNull() ?: 0
                        append("Sub")
                        if (dub == 1) append(" / Dub")
                    }
                }
            }
        } else {
            emptyList()
        }

        return episodes.sortedByDescending { it.episode_number }
    }

    // ─── Video ────────────────────────────────────────────────────────────────

    private val playlistUtils by lazy { PlaylistUtils(client, headers) }
    private val m3u8Integration by lazy { M3u8Integration(client) }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val parts = episode.url.split("|")
        val animeId = parts.getOrNull(0)?.toIntOrNull() ?: return emptyList()
        val epNum = parts.getOrNull(1)?.toIntOrNull() ?: return emptyList()

        val token = ensureSnatchToken() ?: ""
        val data = apiPost("api/loadSVs", mapOf("id" to animeId, "ep" to epNum, "token" to token)) ?: return emptyList()
        val serverObj = data["server"] as? JsonObject ?: return emptyList()

        val excludedServers = preferences.getStringSet(PREF_EXCLUDE_SERVERS_KEY, emptySet()) ?: emptySet()
        val excludedTypes = preferences.getStringSet(PREF_EXCLUDE_TYPE_KEY, emptySet()) ?: emptySet()

        val hosterMap = mutableMapOf<String, MutableList<Pair<String, String>>>()

        for ((audioType, serversEl) in serverObj) {
            val audioLabel = when (audioType) {
                "sub" -> "SUB"
                "dub" -> "DUB"
                "soft-sub" -> "SOFT-SUB"
                else -> audioType.uppercase()
            }
            if (excludedTypes.any { it.equals(audioLabel, ignoreCase = true) }) continue

            val serverList = serversEl as? JsonArray ?: continue
            for (serverEl in serverList) {
                val serverInfo = serverEl as? JsonObject ?: continue
                val title = serverInfo["title"]?.jsonPrimitive?.content ?: continue
                val source = serverInfo["source"]?.jsonPrimitive?.content ?: continue
                if (excludedServers.any { it.equals(title, ignoreCase = true) }) continue

                hosterMap.getOrPut(title) { mutableListOf() }.add(audioLabel to source)
            }
        }

        val prefServer = preferences.getString(PREF_SERVER_KEY, PREF_SERVER_DEFAULT) ?: PREF_SERVER_DEFAULT
        val prefType = preferences.getString(PREF_TYPE_KEY, PREF_TYPE_DEFAULT) ?: PREF_TYPE_DEFAULT

        return hosterMap.map { (title, sources) ->
            Hoster(
                hosterName = title,
                hosterUrl = sources.joinToString(",") { "${it.first}|${it.second}" },
            )
        }.sortedWith(
            compareByDescending<Hoster> { it.hosterName.contains(prefServer, ignoreCase = true) }
                .thenByDescending { it.hosterUrl.contains(prefType, ignoreCase = true) },
        )
    }

    private suspend fun executeWith429Retry(request: Request, maxRetries: Int = 2): Response {
        var attempt = 0
        while (true) {
            val waitMs = rateLimitUntilMs - System.currentTimeMillis()
            if (waitMs > 0L) {
                delay(waitMs.coerceAtMost(12_000L))
            }
            val response = client.newCall(request).execute()
            if (response.code != 429 || attempt >= maxRetries) {
                return response
            }
            val retryAfterMs = response.header("Retry-After")?.toLongOrNull()?.times(1000L)?.coerceIn(2_000L, 12_000L)
                ?: (3_000L * (attempt + 1))
            response.close()
            rateLimitUntilMs = maxOf(rateLimitUntilMs, System.currentTimeMillis() + retryAfterMs)
            attempt++
            delay(retryAfterMs)
        }
    }

    private val browserSnatch: JsonObject by lazy {
        json.parseToJsonElement(BROWSER_SNATCH_JSON).jsonObject
    }

    private fun sha256Prefix(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.take(8).joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }
    }

    private fun buildBrowserExtra(origin: String, animeId: Int): JsonObject = buildJsonObject {
        put("userAgent", BROWSER_USER_AGENT)
        put("webdriver", false)
        put("token", snatchToken ?: "")
        put("language", BROWSER_LANGUAGE)
        put("isMobile", true)
        put("languages", JsonArray(listOf(JsonPrimitive(BROWSER_LANGUAGE), JsonPrimitive("en"))))
        put("animeID", animeId)
        put("timezone", BROWSER_TIMEZONE)
        put("referrer", "$origin/")
        put(
            "screen",
            buildJsonObject {
                put("width", 1080)
                put("height", 2400)
                put("availWidth", 1080)
                put("availHeight", 2400)
                put("pixelRatio", JsonPrimitive(2.625))
            },
        )
        put(
            "viewport",
            buildJsonObject {
                put("width", 412)
                put("height", 915)
            },
        )
        put("isFullscreen", false)
        put("timestamp", System.currentTimeMillis())
        put(
            "frame",
            buildJsonObject {
                put("isTop", true)
                put("isSelf", true)
                put("parentIsTop", true)
                put("tokenExists", true)
                put("functionExists", true)
            },
        )
        put("clientNonce", UUID.randomUUID().toString().replace("-", ""))
    }

    private suspend fun submitVerificationOnce(origin: String, challenge: String, animeId: Int): Pair<Boolean, String> {
        val body = buildJsonObject {
            put("challenge", challenge)
            put("snatch", browserSnatch)
            put("extra", buildBrowserExtra(origin, animeId))
        }.toString()
        val request = Request.Builder()
            .url("$origin/video/${System.currentTimeMillis()}")
            .headers(
                headers.newBuilder()
                    .set("Content-Type", "application/json")
                    .set("Accept", "*/*")
                    .set("Referer", "$origin/")
                    .set("Origin", origin)
                    .build(),
            )
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        return try {
            executeWith429Retry(request).use { response ->
                if (!response.isSuccessful) return Pair(false, "")
                val text = response.body.string()
                val obj = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: return Pair(false, "")
                val success = obj["success"]?.jsonPrimitive?.booleanOrNull == true
                Pair(success, obj["message"]?.jsonPrimitive?.content ?: "")
            }
        } catch (_: Exception) {
            Pair(false, "")
        }
    }

    private suspend fun submitVerification(origin: String, challenge: String, animeId: Int): Boolean {
        if (ensureSnatchToken().isNullOrBlank()) return false
        val first = submitVerificationOnce(origin, challenge, animeId)
        if (first.first) return true
        if (!first.second.contains("token", ignoreCase = true)) return false
        synchronized(this) { snatchToken = null }
        if (ensureSnatchToken().isNullOrBlank()) return false
        return submitVerificationOnce(origin, challenge, animeId).first
    }

    private suspend fun submitBrowserCheck(origin: String, html: String, animeId: Int): Boolean {
        val challenge = Regex("""["']([0-9a-f]{32})["']""").find(html)?.groupValues?.get(1) ?: return false
        return submitVerification(origin, challenge, animeId)
    }

    private suspend fun solveCaptcha(origin: String, html: String, animeId: Int): Boolean {
        val targetName = Regex("""OBJECT_NAME\s*=\s*['"]([^'"]+)['"]""")
            .find(html)?.groupValues?.get(1) ?: return false
        val poolJson = Regex("""OBJECT_POOL\s*=\s*(\[[\s\S]*?\]);""")
            .find(html)?.groupValues?.get(1) ?: return false
        val pool = runCatching { json.parseToJsonElement(poolJson).jsonArray }.getOrNull() ?: return false
        val candidates = pool.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val challenge = obj["challenge"]?.jsonPrimitive?.content ?: return@mapNotNull null
            val svg = obj["svg"]?.jsonPrimitive?.content ?: return@mapNotNull null
            challenge to CAPTCHA_ICON_HASHES[sha256Prefix(svg)]
        }
        if (candidates.isEmpty()) return false
        val ordered = candidates.sortedBy { (_, name) ->
            when {
                name == targetName -> 0
                name == null -> 1
                else -> 2
            }
        }
        for ((challenge, _) in ordered) {
            if (submitVerification(origin, challenge, animeId)) return true
            delay(1_200)
        }
        return false
    }

    private suspend fun fetchVideoPageHtml(videoUrl: String, animeId: Int): String? {
        var origin = videoUrl.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}" } ?: baseUrl
        repeat(3) {
            val fetchedAt = System.currentTimeMillis()
            val (pageOrigin, html) = executeWith429Retry(
                Request.Builder()
                    .url(videoUrl)
                    .headers(
                        headers.newBuilder()
                            .set("Referer", "$origin/")
                            .build(),
                    )
                    .build(),
            ).use { response ->
                if (!response.isSuccessful) return null
                val finalUrl = response.request.url
                "${finalUrl.scheme}://${finalUrl.host}" to response.body.string()
            }
            origin = pageOrigin
            val captcha = html.contains("OBJECT_POOL")
            val hasSessionScript = html.contains("session.js") ||
                html.contains("Checking your browser", ignoreCase = true)
            val browserCheck = !captcha && hasSessionScript
            if (!captcha && !browserCheck) return html
            val verified = gateMutex.withLock {
                if (lastGateVerifiedAt >= fetchedAt) {
                    true
                } else {
                    val ok = if (captcha) {
                        solveCaptcha(origin, html, animeId)
                    } else {
                        submitBrowserCheck(origin, html, animeId)
                    }
                    if (ok) lastGateVerifiedAt = System.currentTimeMillis()
                    ok
                }
            }
            if (!verified) {
                throw BrowserCheckException("AniSnatch browser verification failed. Try again in a moment.")
            }
            delay(500)
        }
        throw BrowserCheckException("AniSnatch browser verification did not complete. Try again in a moment.")
    }

    private class BrowserCheckException(message: String) : Exception(message)

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> {
        val serverName = hoster.hosterName
        val sourcesEncoded = hoster.hosterUrl.split(",")

        var browserCheckError: BrowserCheckException? = null
        val videos = sourcesEncoded.flatMap { item ->
            try {
                val parts = item.split("|")
                val audioPrefix = parts.getOrNull(0) ?: ""
                val source = parts.getOrNull(1) ?: return@flatMap emptyList<Video>()

                val sourceParts = source.split("/")
                val sourceType = sourceParts.getOrNull(0) ?: return@flatMap emptyList<Video>()

                when (sourceType.lowercase()) {
                    "vibeplayer" -> {
                        val sourceData = sourceParts.getOrNull(1) ?: return@flatMap emptyList<Video>()
                        val playerUrl = try {
                            String(Base64.decode(sourceData, Base64.DEFAULT), Charsets.UTF_8)
                        } catch (e: Exception) {
                            null
                        }
                        if (playerUrl != null) {
                            resolveVibePlayer(playerUrl, audioPrefix, serverName)
                        } else {
                            resolveVideoPage(source, audioPrefix, serverName)
                        }
                    }

                    else -> {
                        resolveVideoPage(source, audioPrefix, serverName)
                    }
                }
            } catch (e: BrowserCheckException) {
                browserCheckError = e
                emptyList()
            } catch (_: Exception) {
                emptyList()
            }
        }
        if (videos.isEmpty()) {
            browserCheckError?.let { throw it }
        }
        return videos
    }

    private suspend fun resolveVideoPage(source: String, audioPrefix: String, serverName: String): List<Video> = try {
        val videoUrl = "$baseUrl/video/$source"
        val animeId = source.substringAfterLast("/").substringBefore("-").toIntOrNull() ?: 0
        val html = fetchVideoPageHtml(videoUrl, animeId) ?: return emptyList()

        var targetUrl = videoUrl
        var targetHtml = html

        // Check if iframe or streamURL is present
        val iframeMatch = Regex("""<iframe[^>]+src=["']([^"']+)["']""", RegexOption.IGNORE_CASE).find(html)
        val streamUrlMatch = Regex("""streamURL\s*=\s*['"]([^'"]+)['"]""").find(html)
        val rawEmbedUrl = iframeMatch?.groupValues?.get(1) ?: streamUrlMatch?.groupValues?.get(1)

        if (!rawEmbedUrl.isNullOrBlank()) {
            val resolvedEmbedUrl = when {
                rawEmbedUrl.startsWith("//") -> "https:$rawEmbedUrl"
                rawEmbedUrl.startsWith("/") -> "$baseUrl$rawEmbedUrl"
                rawEmbedUrl.startsWith("http") -> rawEmbedUrl
                else -> "https://$rawEmbedUrl"
            }
            targetUrl = resolvedEmbedUrl
            targetHtml = executeWith429Retry(
                Request.Builder()
                    .url(targetUrl)
                    .headers(
                        headers.newBuilder()
                            .set("Referer", videoUrl)
                            .build(),
                    )
                    .build(),
            ).use { resp ->
                if (!resp.isSuccessful) return emptyList()
                resp.body.string()
            }
        }

        val videos = mutableListOf<Video>()
        val subtitleTracks = mutableListOf<Track>()

        // Extract subtitles if present
        try {
            val subsMatch = Regex("""subtitles:\s*(\[[\s\S]*?\])""").find(targetHtml)
            if (subsMatch != null) {
                val subsArr = json.parseToJsonElement(subsMatch.groupValues[1]) as? JsonArray
                if (subsArr != null) {
                    for (sub in subsArr) {
                        val subObj = sub as? JsonObject ?: continue
                        val file = subObj["file"]?.jsonPrimitive?.content ?: continue
                        val label = subObj["label"]?.jsonPrimitive?.content ?: "English"
                        subtitleTracks.add(Track(file, label))
                    }
                }
            }
        } catch (_: Exception) {}

        val origin = targetUrl.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}" } ?: ""
        val streamHeaders = headers.newBuilder()
            .set("Referer", targetUrl)
            .apply {
                if (origin.isNotEmpty()) set("Origin", origin)
            }
            .build()

        // 1. Extract from srcs: [...]
        val srcsMatch = Regex("""srcs:\s*(\[[\s\S]*?\])""").find(targetHtml)
        if (srcsMatch != null) {
            val jsonArr = json.parseToJsonElement(srcsMatch.groupValues[1]) as? JsonArray
            if (jsonArr != null) {
                for (item in jsonArr) {
                    val itemObj = item as? JsonObject ?: continue
                    val url = itemObj["url"]?.jsonPrimitive?.content ?: continue
                    val label = itemObj["label"]?.jsonPrimitive?.content ?: "HD"
                    val type = itemObj["type"]?.jsonPrimitive?.content ?: if (url.contains(".m3u8")) "hls" else "mp4"

                    when (type.lowercase()) {
                        "hls" -> {
                            val hlsVideos = try {
                                playlistUtils.extractFromHls(
                                    playlistUrl = url,
                                    referer = targetUrl,
                                    masterHeaders = streamHeaders,
                                    videoHeaders = streamHeaders,
                                    videoNameGen = { quality -> "$audioPrefix - $serverName - $quality" },
                                    subtitleList = subtitleTracks,
                                )
                            } catch (_: Exception) {
                                emptyList()
                            }
                            if (hlsVideos.isNotEmpty()) {
                                videos.addAll(m3u8Integration.processVideoList(hlsVideos, force = true))
                            } else {
                                videos.addAll(
                                    m3u8Integration.processVideoList(
                                        listOf(
                                            Video(
                                                videoUrl = url,
                                                videoTitle = "$audioPrefix - $serverName - $label",
                                                headers = streamHeaders,
                                                subtitleTracks = subtitleTracks,
                                            ),
                                        ),
                                        force = true,
                                    ),
                                )
                            }
                        }

                        "dash" -> {
                            val dashVideos = try {
                                playlistUtils.extractFromDash(
                                    mpdUrl = url,
                                    videoNameGen = { quality -> "$audioPrefix - $serverName - $quality" },
                                    mpdHeaders = streamHeaders,
                                    videoHeaders = streamHeaders,
                                    referer = targetUrl,
                                    subtitleList = subtitleTracks,
                                )
                            } catch (_: Exception) {
                                emptyList()
                            }
                            videos.addAll(dashVideos)
                        }

                        else -> {
                            videos.add(
                                Video(
                                    videoUrl = url,
                                    videoTitle = "$audioPrefix - $serverName - $label",
                                    headers = streamHeaders,
                                    subtitleTracks = subtitleTracks,
                                ),
                            )
                        }
                    }
                }
            }
        }

        // 2. Extract from src: {...}
        if (videos.isEmpty()) {
            val srcMatch = Regex("""src:\s*(\{[\s\S]*?\})""").find(targetHtml)
            if (srcMatch != null) {
                val jsonObj = json.parseToJsonElement(srcMatch.groupValues[1]) as? JsonObject
                var url = jsonObj?.get("url")?.jsonPrimitive?.content
                if (url.isNullOrBlank()) {
                    val enc = jsonObj?.get("enc")?.jsonPrimitive?.content ?: ""
                    url = decryptEncPayload(enc).takeIf { it.isNotBlank() }
                }
                val type = jsonObj?.get("type")?.jsonPrimitive?.content ?: if (url?.contains(".mpd") == true) "dash" else "hls"
                if (!url.isNullOrBlank()) {
                    when (type.lowercase()) {
                        "dash" -> {
                            val dashVideos = try {
                                playlistUtils.extractFromDash(
                                    mpdUrl = url,
                                    videoNameGen = { quality -> "$audioPrefix - $serverName - $quality" },
                                    mpdHeaders = streamHeaders,
                                    videoHeaders = streamHeaders,
                                    referer = targetUrl,
                                    subtitleList = subtitleTracks,
                                )
                            } catch (_: Exception) {
                                emptyList()
                            }
                            videos.addAll(dashVideos)
                        }

                        "mp4" -> {
                            videos.add(
                                Video(
                                    videoUrl = url,
                                    videoTitle = "$audioPrefix - $serverName",
                                    headers = streamHeaders,
                                    subtitleTracks = subtitleTracks,
                                ),
                            )
                        }

                        else -> {
                            val hlsVideos = try {
                                playlistUtils.extractFromHls(
                                    playlistUrl = url,
                                    referer = targetUrl,
                                    masterHeaders = streamHeaders,
                                    videoHeaders = streamHeaders,
                                    videoNameGen = { quality -> "$audioPrefix - $serverName - $quality" },
                                    subtitleList = subtitleTracks,
                                )
                            } catch (_: Exception) {
                                emptyList()
                            }
                            if (hlsVideos.isNotEmpty()) {
                                videos.addAll(m3u8Integration.processVideoList(hlsVideos, force = true))
                            } else {
                                videos.addAll(
                                    m3u8Integration.processVideoList(
                                        listOf(
                                            Video(
                                                videoUrl = url,
                                                videoTitle = "$audioPrefix - $serverName",
                                                headers = streamHeaders,
                                                subtitleTracks = subtitleTracks,
                                            ),
                                        ),
                                        force = true,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }

        // 3. Fallback: search for m3u8 URL anywhere in page
        if (videos.isEmpty()) {
            val m3u8Regex = Regex("""["']?(https?://[^"'s\s]+\.m3u8[^"'s\s]*)["']?""")
            val m3u8Url = m3u8Regex.find(targetHtml)?.groupValues?.get(1)
            if (!m3u8Url.isNullOrBlank()) {
                val hlsVideos = try {
                    playlistUtils.extractFromHls(
                        playlistUrl = m3u8Url,
                        referer = targetUrl,
                        masterHeaders = streamHeaders,
                        videoHeaders = streamHeaders,
                        videoNameGen = { quality -> "$audioPrefix - $serverName - $quality" },
                        subtitleList = subtitleTracks,
                    )
                } catch (_: Exception) {
                    emptyList()
                }
                if (hlsVideos.isNotEmpty()) {
                    videos.addAll(m3u8Integration.processVideoList(hlsVideos, force = true))
                } else {
                    videos.addAll(
                        m3u8Integration.processVideoList(
                            listOf(
                                Video(
                                    videoUrl = m3u8Url,
                                    videoTitle = "$audioPrefix - $serverName",
                                    headers = streamHeaders,
                                    subtitleTracks = subtitleTracks,
                                ),
                            ),
                            force = true,
                        ),
                    )
                }
            }
        }

        videos
    } catch (e: BrowserCheckException) {
        throw e
    } catch (e: Exception) {
        emptyList()
    }

    private fun resolveVibePlayer(playerUrl: String, audioPrefix: String, serverName: String): List<Video> {
        return try {
            val pageResp = client.newCall(
                okhttp3.Request.Builder()
                    .url(playerUrl)
                    .headers(
                        headers.newBuilder()
                            .set("User-Agent", headers["User-Agent"] ?: "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
                            .set("Referer", "$baseUrl/")
                            .build(),
                    )
                    .build(),
            ).execute()
            val html = pageResp.body.string()

            // Look for m3u8 URL in page source
            val m3u8Regex = Regex("""["']?(https?://[^"'s\s]+\.m3u8[^"'s\s]*)["']?""")
            val m3u8Url = m3u8Regex.find(html)?.groupValues?.get(1) ?: return emptyList()

            val origin = playerUrl.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}" } ?: ""
            val streamHeaders = headers.newBuilder()
                .set("Referer", playerUrl)
                .apply {
                    if (origin.isNotEmpty()) set("Origin", origin)
                }
                .build()

            val hlsVideos = try {
                playlistUtils.extractFromHls(
                    playlistUrl = m3u8Url,
                    referer = playerUrl,
                    masterHeaders = streamHeaders,
                    videoHeaders = streamHeaders,
                    videoNameGen = { quality -> "$audioPrefix - $serverName - $quality" },
                )
            } catch (_: Exception) {
                emptyList()
            }

            if (hlsVideos.isNotEmpty()) {
                m3u8Integration.processVideoList(hlsVideos, force = true)
            } else {
                m3u8Integration.processVideoList(
                    listOf(
                        Video(
                            videoUrl = m3u8Url,
                            videoTitle = "$audioPrefix - $serverName",
                            headers = streamHeaders,
                        ),
                    ),
                    force = true,
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }
}
