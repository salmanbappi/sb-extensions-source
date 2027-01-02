package eu.kanade.tachiyomi.animeextension.all.moviebox

import android.app.Application
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.util.Base64
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.animeextension.all.moviebox.extractors.M3u8Integration
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Track
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.animesource.online.AnimeHttpSource
import eu.kanade.tachiyomi.lib.episodemetadatafetcher.EpisodeMetadataFetcher
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.model.Related
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.getPreferencesLazy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import uy.kohesive.injekt.injectLazy
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket

@Source
abstract class MovieBox :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = false

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()

    private val m3u8Integration by lazy { M3u8Integration(client) }

    private val detailsCache = object : LinkedHashMap<String, Pair<Long, JsonElement>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<Long, JsonElement>>?): Boolean = size > 20
    }

    private fun getCachedDetails(id: String): JsonElement? = synchronized(detailsCache) {
        val entry = detailsCache[id] ?: return null
        if (System.currentTimeMillis() - entry.first < 60_000L) {
            entry.second
        } else {
            detailsCache.remove(id)
            null
        }
    }

    private fun putCachedDetails(id: String, element: JsonElement) {
        synchronized(detailsCache) {
            detailsCache[id] = Pair(System.currentTimeMillis(), element)
        }
    }

    private val metadataFetcher by lazy {
        EpisodeMetadataFetcher(client, json)
    }

    private val videoListCache = ConcurrentHashMap<String, Pair<Long, List<Video>>>()
    private val detailPathCache = ConcurrentHashMap<String, String>()

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        val parts = episode.url.split("|")
        if (parts.size < 4) return emptyList()

        val se = parts[0]
        val ep = parts[1]
        val idsString = parts[2]
        val mainDetailPath = parts[3]
        val excluded = preferences.getStringSet(PREF_AUDIO_EXCLUDE_KEY, emptySet()) ?: emptySet()

        val subjectIds = idsString.split("~~").mapIndexedNotNull { index, item ->
            val p = item.split(":", limit = 2)
            if (p.size == 2) {
                val sid = p[0]
                val langAndDp = p[1]
                val lang = langAndDp.substringBefore("^")
                val dp = if (langAndDp.contains("^")) {
                    langAndDp.substringAfter("^")
                } else if (index == 0) {
                    mainDetailPath
                } else {
                    ""
                }
                Triple(sid, lang, dp)
            } else {
                null
            }
        }

        val activeSubjects = subjectIds.filterNot { sub ->
            excluded.any { pref -> matchesLanguage(sub.second, pref) }
        }.ifEmpty { subjectIds }

        val preferredAudio = preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT) ?: PREF_AUDIO_DEFAULT
        return activeSubjects.sortedByDescending { matchesLanguage(it.second, preferredAudio) }.map { (sid, lang, dp) ->
            Hoster(
                hosterName = lang.ifBlank { "MovieBox" },
                hosterUrl = "$se|$ep|$sid|$lang|$dp|$mainDetailPath",
            )
        }
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = withContext(Dispatchers.IO) {
        val parts = hoster.hosterUrl.split("|", limit = 6)
        if (parts.size < 6) return@withContext emptyList()

        val se = parts[0]
        val ep = parts[1]
        val sid = parts[2]
        val lang = parts[3]
        val dp = parts[4]
        val mainDetailPath = parts[5]

        val enableDash = preferences.getBoolean(PREF_ENABLE_DASH_KEY, PREF_ENABLE_DASH_DEFAULT)
        val cacheKey = "$se|$ep|$sid|$lang|$mainDetailPath|$enableDash"
        val cached = videoListCache[cacheKey]
        if (cached != null && System.currentTimeMillis() - cached.first < 15 * 60 * 1000L && cached.second.isNotEmpty()) {
            return@withContext cached.second.sortVideos()
        }

        val videos = fetchVideosForSubject(sid, lang, se, ep, dp)
        val sorted = videos.sortVideos()
        val processed = m3u8Integration.processVideoList(sorted) { it.headers?.get("X-MB-Token").isNullOrBlank() }
        if (processed.isNotEmpty()) {
            videoListCache[cacheKey] = Pair(System.currentTimeMillis(), processed)
            val nextEpNum = ep.toIntOrNull()?.plus(1)
            if (nextEpNum != null && se.toIntOrNull() != null) {
                CoroutineScope(Dispatchers.IO).launch {
                    prefetchEpisodeVideos(listOf(Triple(sid, lang, dp)), se, nextEpNum.toString(), mainDetailPath)
                }
            }
        }
        processed
    }

    private suspend fun prefetchEpisodeVideos(
        subjects: List<Triple<String, String, String>>,
        se: String,
        nextEp: String,
        mainDetailPath: String,
    ) {
        val enableDash = preferences.getBoolean(PREF_ENABLE_DASH_KEY, PREF_ENABLE_DASH_DEFAULT)
        val excluded = preferences.getStringSet(PREF_AUDIO_EXCLUDE_KEY, emptySet()) ?: emptySet()
        val nextCacheKey = "$se|$nextEp|$mainDetailPath|$enableDash|${excluded.sorted().joinToString(",")}"
        if (videoListCache.containsKey(nextCacheKey)) return
        try {
            val nextVideos = coroutineScope {
                subjects.map { (sid, lang, dp) ->
                    async { fetchVideosForSubject(sid, lang, se, nextEp, dp) }
                }.awaitAll().flatten()
            }
            val sorted = nextVideos.sortVideos()
            val processed = m3u8Integration.processVideoList(sorted) { it.headers?.get("X-MB-Token").isNullOrBlank() }
            if (processed.isNotEmpty()) {
                videoListCache[nextCacheKey] = Pair(System.currentTimeMillis(), processed)
            }
        } catch (_: Exception) {
            // Background prefetch failure ignored
        }
    }

    private val apiHosts = listOf(
        "https://api3.aoneroom.com",
        "https://api4sg.aoneroom.com",
        "https://api6.aoneroom.com",
        "https://api7.aoneroom.com",
        "https://api5.aoneroom.com",
        "https://api4.aoneroom.com",
        "https://apig.inmoviebox.com",
    )

    @Volatile
    private var lastWorkingHost: String? = null

    @Volatile
    private var lastTokenFetchFailureAt: Long = 0L

    private fun getOrderedCandidateHosts(): List<String> {
        val preferredHost = getPreferredHost()
        val sticky = lastWorkingHost?.takeIf { it in apiHosts }
        return buildList {
            if (isH5Mode() || preferredHost in apiHosts) add(preferredHost)
            if (!sticky.isNullOrBlank() && sticky != preferredHost) add(sticky)
            apiHosts.forEach { if (it != preferredHost && it != sticky) add(it) }
        }
    }

    private val signingKeyDefault = "NzZpUmwwN3MweFNOOWpxbUVXQXQ3OUVCSlp1bElRSXNWNjRGWnIyTw=="

    // Alternate request-signing key (observed in the official app and used as a
    // retry leg by CNC's CloudStream MovieBoxProvider): when the primary key
    // stops producing accepted signatures (server-side rotation), the same
    // canonical string is re-signed with this key and the request retried once.
    private val signingKeyAlt = "WHFuMm5uTzQxL0w5Mm8xaXVYaFNMSFRiWHZZNFo1Wlo2Mm04bVNMQQ=="

    // The mobile BFF returns the real streams (instead of the 23-second guest
    // decoy) only when version_code is 50020132 or lower and the request carries
    // the certificate-salted X-Client-Build stamp. Version codes 50020139+ get
    // the decoy even with the stamp.
    private val clientBuildCertSha256 = "03d4b741632d136bc23e2de4c6adcdb7712f1980b619c183221801730bbd0410"
    private val clientBuildSalt = "oneroom"

    private val secureRandom by lazy { SecureRandom() }

    // Native TV BFF host, used as a fallback when the mobile play-info stream
    // is DASH-only and DASH is disabled. It returns the real `resources[]` list
    // using the same mobile signing key and headers, with no account/login.
    private val tvBffHost = "https://tv.aoneroom.com"

    // The stream/resource CDNs (sacdn/macdn/bcdn.hakunaymatata.com, *.aoneroom.com)
    // reject desktop browser UAs with HTTP 428 Forbidden; only the Android app's
    // Cronet UA is served. Video and API requests must both carry this UA.
    private val movieboxAppUa by lazy {
        val osVersion = Build.VERSION.RELEASE?.takeIf { it.isNotBlank() } ?: "13"
        val model = Build.MODEL?.takeIf { it.isNotBlank() } ?: "M2101K6P"
        val buildId = Build.ID?.takeIf { it.isNotBlank() } ?: "TKQ1.221013.002"
        val locale = Locale.getDefault()
        val lang = locale.language.ifBlank { "en" }
        val country = locale.country.ifBlank { "US" }
        "com.community.oneroom/50020142 (Linux; U; Android $osVersion; ${lang}_$country; $model; Build/$buildId; Cronet/145.0.7582.0)"
    }

    private fun saveToken(token: String?) {
        if (!token.isNullOrBlank() && isTokenValid(token)) {
            bearerToken = token
            lastTokenFetchFailureAt = 0L
            preferences.edit().putString("moviebox_bearer_token", token).apply()
        }
    }

    private fun saveTokenFromHeader(xUser: String?) {
        if (xUser.isNullOrBlank()) return
        val tokenRegex = """"token"\s*:\s*"([^"]+)"""".toRegex()
        val token = tokenRegex.find(xUser)?.groupValues?.get(1)
        saveToken(token)
    }

    private fun getCachedToken(): String {
        synchronized(this) {
            if (isTokenValid(bearerToken)) return bearerToken!!
            val saved = preferences.getString("moviebox_bearer_token", null)
            if (isTokenValid(saved)) {
                bearerToken = saved
                return saved!!
            }
            if (System.currentTimeMillis() - lastTokenFetchFailureAt < 30_000L) {
                return ""
            }

            val candidateHosts = getOrderedCandidateHosts().filter { isMobileApi(it) }
            for (host in candidateHosts) {
                val url = "$host/wefeed-mobile-bff/tab/ranking-list?tabId=0&categoryType=4516404531735022304&page=1&perPage=1"
                val request = GET(url, getApiHeaders(url, forceNoToken = true))
                try {
                    client.newCall(request).execute().use { response ->
                        val xUser = response.header("x-user")
                        if (!xUser.isNullOrBlank()) {
                            val tokenRegex = """"token"\s*:\s*"([^"]+)"""".toRegex()
                            val token = tokenRegex.find(xUser)?.groupValues?.get(1)
                            if (!token.isNullOrBlank() && isTokenValid(token)) {
                                saveToken(token)
                                return token
                            }
                        }
                    }
                } catch (_: Exception) {
                    // ignore
                }
            }
            lastTokenFetchFailureAt = System.currentTimeMillis()
            return ""
        }
    }

    override fun headersBuilder(): Headers.Builder = super.headersBuilder()
        .add("Referer", "https://moviebox.ph/")
        .add("Origin", "https://moviebox.ph")
        .add("Accept", "application/json")

    private fun getApiHeaders(url: String, method: String = "GET", body: String? = null, token: String? = null, isDetails: Boolean = false, isPlayback: Boolean = false, forceNoToken: Boolean = false, useAltKey: Boolean = false): Headers {
        val timestamp = System.currentTimeMillis()
        val contentType = if (method == "POST") "application/json; charset=utf-8" else "application/json"

        return Headers.Builder()
            .add("user-agent", movieboxAppUa)
            .add("accept", "application/json")
            .add("content-type", contentType)
            .add("connection", "keep-alive")
            .add("x-client-token", generateXClientToken(timestamp))
            .add("x-client-build", generateXClientBuild(timestamp))
            .add("x-tr-signature", generateXTrSignature(method, "application/json", contentType, url, body, timestamp = timestamp, useAltKey = useAltKey))
            .add("x-client-info", getClientInfo(if (isPlayback) PLAYBACK_VERSION_CODE else CLIENT_VERSION_CODE))
            .add("x-client-status", "0")
            .apply {
                if (isDetails) add("x-play-mode", "2")
                if (isPlayback) add("x-play-mode", "1")
                if (!forceNoToken) {
                    val activeToken = if (isTokenValid(token)) token!! else getCachedToken()
                    if (activeToken.isNotEmpty()) {
                        add("Authorization", "Bearer $activeToken")
                    }
                }
            }
            .build()
    }

    private fun getClientInfo(versionCode: Int = CLIENT_VERSION_CODE): String {
        val locale = Locale.getDefault()
        val brand = Build.BRAND?.takeIf { it.isNotBlank() } ?: "Redmi"
        val model = Build.MODEL?.takeIf { it.isNotBlank() } ?: "M2101K6P"
        val osVersion = Build.VERSION.RELEASE?.takeIf { it.isNotBlank() } ?: "13"
        val systemLanguage = locale.language.ifBlank { "en" }
        val region = locale.country.ifBlank { "US" }
        val timezone = TimeZone.getDefault().id.ifBlank { "UTC" }

        return JsonObject(
            mapOf(
                "package_name" to kotlinx.serialization.json.JsonPrimitive("com.community.oneroom"),
                "version_name" to kotlinx.serialization.json.JsonPrimitive("4.0.05.1221"),
                "version_code" to kotlinx.serialization.json.JsonPrimitive(versionCode),
                "os" to kotlinx.serialization.json.JsonPrimitive("android"),
                "os_version" to kotlinx.serialization.json.JsonPrimitive(osVersion),
                "device_id" to kotlinx.serialization.json.JsonPrimitive(deviceId),
                "install_store" to kotlinx.serialization.json.JsonPrimitive("official"),
                "gaid" to kotlinx.serialization.json.JsonPrimitive("1b2212c1-dadf-43c3-a0c8-bd6ce48ae22d"),
                "brand" to kotlinx.serialization.json.JsonPrimitive(brand),
                "model" to kotlinx.serialization.json.JsonPrimitive(model),
                "system_language" to kotlinx.serialization.json.JsonPrimitive(systemLanguage),
                "net" to kotlinx.serialization.json.JsonPrimitive("NETWORK_WIFI"),
                "region" to kotlinx.serialization.json.JsonPrimitive(region),
                "timezone" to kotlinx.serialization.json.JsonPrimitive(timezone),
                "sp_code" to kotlinx.serialization.json.JsonPrimitive(""),
            ),
        ).toString()
    }

    private fun generateXClientToken(timestamp: Long): String {
        val tsStr = timestamp.toString()
        val hash = tsStr.reversed().md5()
        return "$tsStr,$hash"
    }

    private fun generateXClientBuild(timestamp: Long): String {
        val stamp = "${timestamp / 1000}${(timestamp % 1000).toString().padStart(3, '0')}000${secureRandom.nextInt(1000)}"
        val hash = "$clientBuildCertSha256$clientBuildSalt$stamp".md5()
        return "$stamp.$hash"
    }

    private val deviceId by lazy {
        val saved = preferences.getString("moviebox_device_id", null)
        if (!saved.isNullOrBlank()) {
            saved
        } else {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            bytes.joinToString("") { "%02x".format(it) }.also {
                preferences.edit().putString("moviebox_device_id", it).apply()
            }
        }
    }

    private fun String.md5(): String = toByteArray().md5()

    private fun ByteArray.md5(): String = MessageDigest.getInstance("MD5").digest(this)
        .joinToString("") { "%02x".format(it) }

    private fun buildCanonicalString(
        method: String,
        accept: String?,
        contentType: String?,
        url: String,
        body: String?,
        timestamp: Long,
    ): String {
        val parsed = Uri.parse(url)
        val path = parsed.path ?: ""

        val query = if (!parsed.queryParameterNames.isNullOrEmpty()) {
            parsed.queryParameterNames.sorted().joinToString("&") { key ->
                parsed.getQueryParameters(key).joinToString("&") { value ->
                    "$key=$value"
                }
            }
        } else {
            ""
        }

        val canonicalUrl = if (query.isNotEmpty()) "$path?$query" else path

        val bodyBytes = body?.toByteArray(Charsets.UTF_8)
        val bodyHash = if (bodyBytes != null) {
            val trimmed = if (bodyBytes.size > 102400) bodyBytes.copyOfRange(0, 102400) else bodyBytes
            md5ByteArray(trimmed)
        } else {
            ""
        }

        val bodyLength = bodyBytes?.size?.toString() ?: ""
        return "${method.uppercase()}\n${accept ?: ""}\n${contentType ?: ""}\n$bodyLength\n$timestamp\n$bodyHash\n$canonicalUrl"
    }

    private fun md5ByteArray(input: ByteArray): String = MessageDigest.getInstance("MD5").digest(input)
        .joinToString("") { "%02x".format(it) }

    private fun generateXTrSignature(
        method: String,
        accept: String?,
        contentType: String?,
        url: String,
        body: String? = null,
        timestamp: Long,
        useAltKey: Boolean = false,
    ): String {
        val canonical = buildCanonicalString(method, accept, contentType, url, body, timestamp)

        val secretStr = String(Base64.decode(if (useAltKey) signingKeyAlt else signingKeyDefault, Base64.DEFAULT))
        val secretBytes = Base64.decode(secretStr, Base64.DEFAULT)

        val mac = Mac.getInstance("HmacMD5")
        mac.init(SecretKeySpec(secretBytes, "HmacMD5"))
        val signature = mac.doFinal(canonical.toByteArray(Charsets.UTF_8))
        val signatureB64 = Base64.encodeToString(signature, Base64.NO_WRAP)

        return "$timestamp|2|$signatureB64"
    }

    private fun isMobileApi(host: String): Boolean = host.contains("inmoviebox") || host.contains("aoneroom")

    private fun getPreferredHost(): String = if (isH5Mode()) {
        "https://movieboxhd.net"
    } else {
        val saved = preferences.getString(PREF_HOST_KEY, PREF_HOST_DEFAULT)
        if (saved != null && saved in apiHosts) saved else PREF_HOST_DEFAULT
    }

    private fun isH5Mode(): Boolean = (preferences.getString(PREF_API_MODE_KEY, PREF_API_MODE_DEFAULT) ?: PREF_API_MODE_DEFAULT) == "h5"

    private fun extractRealStreamUrl(rawUrl: String, signCookie: String?): String {
        if (!signCookie.isNullOrBlank()) {
            if (signCookie.contains("urlprefix=")) {
                try {
                    val b64 = signCookie.substringAfter("urlprefix=").substringBefore(";").substringBefore(":sign=")
                        .replace('-', '+').replace('_', '/')
                    val padded = b64 + "=".repeat((4 - b64.length % 4) % 4)
                    val decoded = String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8).trim()
                    if (decoded.startsWith("http")) {
                        val base = if (decoded.endsWith("/")) decoded else "$decoded/"
                        return "${base}index.mpd"
                    }
                } catch (_: Exception) {
                    // ignore and fallback
                }
            }
            if (signCookie.contains("CloudFront-Policy=")) {
                try {
                    val b64 = signCookie.substringAfter("CloudFront-Policy=").substringBefore(";")
                        .replace('-', '+').replace('_', '/')
                    val padded = b64 + "=".repeat((4 - b64.length % 4) % 4)
                    val jsonStr = String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
                    val resource = json.parseToJsonElement(jsonStr).obj?.get("Statement")?.arr?.firstOrNull()?.obj?.get("Resource")?.str
                    if (resource != null && resource.startsWith("http")) {
                        val base = resource.substringBeforeLast("*")
                        val cleanBase = if (base.endsWith("/")) base else "$base/"
                        return "${cleanBase}index.mpd"
                    }
                } catch (_: Exception) {
                    // ignore and fallback
                }
            }
        }
        return rawUrl
    }

    /**
     * MovieBox's H5 API only serves the real streams when both `x-fetc-url` and
     * `x-fetch-thief` end with a U+00A0 character encoded as UTF-8 (C2 A0);
     * without them it returns the 23-second "update the app" decoy video.
     * OkHttp's Headers.Builder rejects non-ASCII header values, so this writes
     * the HTTP request directly to send the exact bytes.
     */
    private fun rawH5Get(urlString: String, headers: Headers): String {
        val url = urlString.toHttpUrlOrNull() ?: throw IOException("Invalid URL: $urlString")
        val host = url.host
        val port = url.port
        val socket = client.sslSocketFactory.createSocket(host, port) as? SSLSocket
            ?: throw IOException("Unable to create TLS socket")
        try {
            socket.soTimeout = 15_000
            socket.sslParameters = socket.sslParameters.apply {
                endpointIdentificationAlgorithm = "HTTPS"
                serverNames = listOf(SNIHostName(host))
            }
            socket.startHandshake()

            val path = buildString {
                append(url.encodedPath)
                url.encodedQuery?.takeIf { it.isNotEmpty() }?.let {
                    append('?').append(it)
                }
            }
            val request = ByteArrayOutputStream()
            fun writeText(value: String) = request.write(value.toByteArray(Charsets.UTF_8))

            writeText("GET $path HTTP/1.1\r\n")
            writeText("Host: $host" + (if (port != 443) ":$port" else "") + "\r\n")
            for (i in 0 until headers.size) {
                val name = headers.name(i)
                if (name.equals("Host", true) ||
                    name.equals("Connection", true) ||
                    name.equals("Content-Length", true) ||
                    name.equals("Accept-Encoding", true) ||
                    name.equals("x-fetc-url", true) ||
                    name.equals("x-fetch-thief", true)
                ) {
                    continue
                }
                writeText("$name: ${headers.value(i)}\r\n")
            }
            // The API expects the UTF-8 encoding of U+00A0 (C2 A0), not a raw
            // 0xA0 byte. Raw 0xA0 makes the server return the 23-second decoy.
            writeText("x-fetc-url: h5sec")
            request.write(byteArrayOf(0xC2.toByte(), 0xA0.toByte()))
            writeText("\r\nx-fetch-thief: everyday")
            request.write(byteArrayOf(0xC2.toByte(), 0xA0.toByte()))
            writeText("\r\nConnection: close\r\n\r\n")

            val output = socket.outputStream
            output.write(request.toByteArray())
            output.flush()

            val raw = readAllBytesLimited(socket.inputStream)
            val headerEnd = findHeaderEnd(raw)
            if (headerEnd < 0) throw IOException("Malformed HTTP response")
            val headerText = String(raw, 0, headerEnd, Charsets.ISO_8859_1)
            val headerLines = headerText.split("\r\n")
            val status = headerLines.firstOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull()
                ?: throw IOException("Malformed HTTP status line")
            val responseHeaders = HashMap<String, String>()
            for (i in 1 until headerLines.size) {
                val line = headerLines[i]
                val separator = line.indexOf(':')
                if (separator > 0) {
                    responseHeaders[line.substring(0, separator).trim().lowercase()] =
                        line.substring(separator + 1).trim()
                }
            }
            var bodyBytes = raw.copyOfRange(headerEnd + 4, raw.size)
            if (responseHeaders["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
                bodyBytes = decodeChunked(bodyBytes)
            }
            if (responseHeaders["content-encoding"]?.contains("gzip", ignoreCase = true) == true) {
                bodyBytes = GZIPInputStream(ByteArrayInputStream(bodyBytes)).use { readAllBytesLimited(it) }
            }
            val body = String(bodyBytes, Charsets.UTF_8)
            if (status !in 200..299) throw IOException("HTTP $status: ${body.take(300)}")
            return body
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun readAllBytesLimited(input: InputStream, limit: Int = 16 * 1024 * 1024): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            total += read
            if (total > limit) throw IOException("Response too large")
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun findHeaderEnd(bytes: ByteArray): Int {
        for (i in 0 until bytes.size - 3) {
            if (bytes[i] == 13.toByte() &&
                bytes[i + 1] == 10.toByte() &&
                bytes[i + 2] == 13.toByte() &&
                bytes[i + 3] == 10.toByte()
            ) {
                return i
            }
        }
        return -1
    }

    private fun decodeChunked(data: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        var position = 0
        while (position < data.size) {
            var lineEnd = position
            while (lineEnd + 1 < data.size &&
                !(data[lineEnd] == 13.toByte() && data[lineEnd + 1] == 10.toByte())
            ) {
                lineEnd++
            }
            if (lineEnd + 1 >= data.size) break
            val sizeLine = String(data, position, lineEnd - position, Charsets.US_ASCII)
                .substringBefore(';')
                .trim()
            val size = sizeLine.toIntOrNull(16) ?: throw IOException("Invalid chunk size")
            position = lineEnd + 2
            if (size == 0) break
            if (position + size > data.size) throw IOException("Truncated chunk")
            output.write(data, position, size)
            position += size
            if (position + 1 < data.size &&
                data[position] == 13.toByte() &&
                data[position + 1] == 10.toByte()
            ) {
                position += 2
            }
        }
        return output.toByteArray()
    }

    private fun safeGetJsonWithHeaders(urlPath: String, isPost: Boolean = false, bodyData: String? = null, token: String? = null, isDetails: Boolean = false, isPlayback: Boolean = false): Pair<JsonElement, Headers>? {
        val candidateHosts = getOrderedCandidateHosts()
        // Throttled-but-valid response kept as a last resort: if every host
        // reports cdnThrottleLevel=1 we still hand back something playable.
        var throttledFallback: Pair<JsonElement, Headers>? = null
        for (host in candidateHosts) {
            val adaptivePath = if (isMobileApi(host)) {
                urlPath
                    .replace("/wefeed-h5api-bff/detail", "/wefeed-mobile-bff/subject-api/get")
                    .replace("/wefeed-h5api-bff/subject/play", "/wefeed-mobile-bff/subject-api/play-info/v2")
                    .replace("/wefeed-h5api-bff/subject/search", "/wefeed-mobile-bff/subject-api/search/v2")
                    .replace("/wefeed-h5api-bff/subject/filter", "/wefeed-mobile-bff/subject-api/list")
                    .replace("/wefeed-h5api-bff/ranking-list/content", "/wefeed-mobile-bff/tab/ranking-list")
            } else {
                urlPath
                    .replace("/wefeed-mobile-bff/subject-api/get", "/wefeed-h5api-bff/detail")
                    .replace("/wefeed-mobile-bff/subject-api/season-info/v2", "/wefeed-h5api-bff/detail")
                    .replace("/wefeed-mobile-bff/subject-api/season-info", "/wefeed-h5api-bff/detail")
                    .replace("/wefeed-mobile-bff/subject-api/play-info/v2", "/wefeed-h5api-bff/subject/play")
                    .replace("/wefeed-mobile-bff/subject-api/play-info", "/wefeed-h5api-bff/subject/play")
                    .replace("/wefeed-mobile-bff/subject-api/search/v2", "/wefeed-h5api-bff/subject/search")
                    .replace("/wefeed-mobile-bff/subject-api/list", "/wefeed-h5api-bff/subject/filter")
                    .replace("/wefeed-mobile-bff/tab/ranking-list", "/wefeed-h5api-bff/ranking-list/content")
            }

            val url = host + adaptivePath

            // Signature rejection / key rotation: retry the same host once with
            // the alternate signing key only on auth/signature status codes.
            for (useAltKey in listOf(false, true)) {
                val request = if (isPost) {
                    val body = bodyData.orEmpty().toRequestBody("application/json; charset=utf-8".toMediaType())
                    POST(url, getApiHeaders(url, "POST", bodyData, token = token, isDetails = isDetails, isPlayback = isPlayback, useAltKey = useAltKey), body)
                } else {
                    GET(url, getApiHeaders(url, token = token, isDetails = isDetails, isPlayback = isPlayback, useAltKey = useAltKey))
                }
                try {
                    client.newCall(request).execute().use { response ->
                        saveTokenFromHeader(response.header("x-user"))
                        val code = response.code
                        // Parameter error (e.g. invalid resource id): trying other hosts won't help.
                        if (code == 400) return null
                        // Auth/signature rejection: allow retry with alternate key.
                        if (code == 401 || code == 403 || code == 407) {
                            continue
                        }
                        // Missing/unacceptable content on this host: move to next host without alt-key retry.
                        if (code == 404 || code == 406) break

                        val body = response.body.string().trim()
                        if (body.isEmpty() || body.contains("<html", ignoreCase = true) || !body.startsWith("{")) break
                        val jsonRes = json.parseToJsonElement(body)
                        if (jsonRes.obj?.get("code")?.jsonPrimitive?.intOrNull != 0) break
                        if (isPlayback && urlPath.contains("play-info")) {
                            val dataObj = jsonRes.obj?.get("data")?.obj
                            val streams = dataObj?.get("streams")?.arr
                            if (streams.isNullOrEmpty()) break
                            // Hosts report cdnThrottleLevel=1 when they front the
                            // throttled sbcdn Edge-Cache CDN (~0.6 MB/s aggregate —
                            // constant buffering) and 0 for the unthrottled
                            // sacdn/CloudFront CDN (~6.7 MB/s). Prefer the fast
                            // CDN; a throttled response is only a last resort.
                            if (dataObj?.get("cdnThrottleLevel")?.jsonPrimitive?.intOrNull == 1) {
                                if (throttledFallback == null) throttledFallback = Pair(jsonRes, response.headers)
                                break
                            }
                            // sacdn.hakunaymatata.com is a WORKING CDN: its URL is
                            // derived from the stream's signCookie (CloudFront-Policy
                            // resource) and plays fine with the full cookie + app UA
                            // (verified live 2026-09). Only genuinely dead hosts
                            // disqualify a response.
                            val onlyBrokenCdn = streams.all {
                                val u = it.obj?.get("url")?.str.orEmpty()
                                val cookie = it.obj?.get("signCookie")?.str.orEmpty()
                                val resolved = extractRealStreamUrl(u, cookie)
                                resolved.contains("b164fbfb43477929") ||
                                    resolved.contains("macdn.aoneroom.com/other/")
                            }
                            if (onlyBrokenCdn) break
                        }
                        lastWorkingHost = host
                        return Pair(jsonRes, response.headers)
                    }
                } catch (_: Exception) {
                    // Network/timeout failure on this host: move to the next host immediately.
                    break
                }
            }
        }
        return throttledFallback
    }

    // Popular
    // Uses the discovery/filter endpoint (paged, ~1M catalog) instead of the
    // ranking list, whose fixed ~52 entries made the catalogue stop scrolling
    // after three pages. Same request shape as the default browse filters.
    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(buildPopularAnimeRequest(page)).execute().use(::parseListingResponse)
    }

    private fun parseListingResponse(response: Response): AnimesPage {
        val data = parseDataObject(response) ?: return AnimesPage(emptyList(), false)
        return parseSubjectListPage(data)
    }

    private fun buildPopularAnimeRequest(page: Int): Request {
        val host = getPreferredHost()
        val path = if (isMobileApi(host)) "/wefeed-mobile-bff/subject-api/list" else "/wefeed-h5api-bff/subject/filter"
        val url = "$host$path"
        val bodyData = JsonObject(
            mutableMapOf(
                "page" to kotlinx.serialization.json.JsonPrimitive(page),
                "perPage" to kotlinx.serialization.json.JsonPrimitive(20),
                "keyword" to kotlinx.serialization.json.JsonPrimitive(""),
                "sort" to kotlinx.serialization.json.JsonPrimitive("ForYou"),
                "channelId" to kotlinx.serialization.json.JsonPrimitive("0"),
                "classify" to kotlinx.serialization.json.JsonPrimitive("All"),
                "genre" to kotlinx.serialization.json.JsonPrimitive("All"),
                "year" to kotlinx.serialization.json.JsonPrimitive("All"),
                "country" to kotlinx.serialization.json.JsonPrimitive("All"),
            ),
        ).toString()
        val body = bodyData.toRequestBody("application/json; charset=utf-8".toMediaType())
        return POST(url, getApiHeaders(url, "POST", bodyData), body)
    }

    // Search & Filters
    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        client.newCall(buildSearchAnimeRequest(page, query, filters)).execute().use(::parseListingResponse)
    }

    private fun buildSearchAnimeRequest(page: Int, query: String, filters: AnimeFilterList): Request {
        val host = getPreferredHost()
        val isMobile = isMobileApi(host)

        // 1. Search with keyword
        if (query.isNotBlank()) {
            val path = if (isMobile) "/wefeed-mobile-bff/subject-api/search/v2" else "/wefeed-h5api-bff/subject/search"
            val url = "$host$path"
            val bodyData = """{"page":$page,"perPage":20,"keyword":"${escapeJson(query)}"}"""
            val body = bodyData.toRequestBody("application/json; charset=utf-8".toMediaType())
            return POST(url, getApiHeaders(url, "POST", bodyData), body)
        }

        // 2. Filtered Browse or Ranking
        val rankingFilter = filters.find { it is RankingFilter } as? RankingFilter
        if (rankingFilter != null && rankingFilter.state > 0) {
            val rankingId = rankingFilter.toId()
            val path = if (isMobile) "/wefeed-mobile-bff/tab/ranking-list" else "/wefeed-h5api-bff/ranking-list/content"
            val url = "$host$path?tabId=0&categoryType=$rankingId&page=$page&perPage=20"
            return GET(url, getApiHeaders(url))
        }

        // 3. Discovery Filters
        val typeFilter = filters.find { it is TypeFilter } as? TypeFilter
        val languageFilter = filters.find { it is LanguageFilter } as? LanguageFilter
        val genreFilter = filters.find { it is GenreFilter } as? GenreFilter
        val yearFilter = filters.find { it is YearFilter } as? YearFilter
        val countryFilter = filters.find { it is CountryFilter } as? CountryFilter
        val sortFilter = filters.find { it is SortFilter } as? SortFilter

        val typeId = typeFilter?.toId() ?: "0"
        val bodyMap = mutableMapOf<String, JsonElement>(
            "page" to kotlinx.serialization.json.JsonPrimitive(page),
            "perPage" to kotlinx.serialization.json.JsonPrimitive(20),
            "keyword" to kotlinx.serialization.json.JsonPrimitive(""),
            "sort" to kotlinx.serialization.json.JsonPrimitive(sortFilter?.toId() ?: "ForYou"),
            "channelId" to kotlinx.serialization.json.JsonPrimitive(if (typeId == "ANIMATION") "0" else typeId),
            "classify" to kotlinx.serialization.json.JsonPrimitive(languageFilter?.toId() ?: "All"),
            "genre" to kotlinx.serialization.json.JsonPrimitive(if (typeId == "ANIMATION") "Animation" else (genreFilter?.toId() ?: "All")),
            "year" to kotlinx.serialization.json.JsonPrimitive(yearFilter?.toId() ?: "All"),
            "country" to kotlinx.serialization.json.JsonPrimitive(countryFilter?.toId() ?: "All"),
        )

        val path = if (isMobile) "/wefeed-mobile-bff/subject-api/list" else "/wefeed-h5api-bff/subject/filter"
        val url = "$host$path"
        val bodyData = JsonObject(bodyMap).toString()
        val body = bodyData.toRequestBody("application/json; charset=utf-8".toMediaType())
        return POST(url, getApiHeaders(url, "POST", bodyData), body)
    }

    /**
     * Extracts the response's "data" object, transparently retrying through the
     * other API hosts when the preferred one answered with something that is
     * not JSON (e.g. a Cloudflare interstitial or an error page). Returns null
     * when nothing usable came back so callers can return an empty page.
     */
    private fun parseDataObject(response: Response): JsonObject? {
        val body = response.body.string().trim()
        if (body.startsWith("{")) {
            return runCatching { json.parseToJsonElement(body) }
                .getOrNull()
                ?.obj
                ?.get("data")
                ?.obj
        }

        val url = response.request.url.toString()
        val path = "/" + url.substringAfter(".com/").substringAfter(".world/")
        return if (response.request.body != null) {
            val buffer = Buffer()
            response.request.body!!.writeTo(buffer)
            val bodyData = buffer.readUtf8()
            safeGetJsonWithHeaders(path, isPost = true, bodyData = bodyData)?.first?.obj?.get("data")?.obj
        } else {
            safeGetJsonWithHeaders(path)?.first?.obj?.get("data")?.obj
        }
    }

    // Details & Episodes
    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate = withContext(Dispatchers.IO) {
        if (!fetchDetails && !fetchEpisodes) {
            return@withContext SAnimeUpdate(anime, episodes)
        }

        val rawSegment = anime.url.substringAfterLast("/")
        val id = rawSegment.substringBefore("|")
        val detailFallback = rawSegment.substringAfter("|", "")
        val host = getPreferredHost()
        val path = if (isMobileApi(host)) "/wefeed-mobile-bff/subject-api/get" else "/wefeed-h5api-bff/detail"
        val param = if (id.all { it.isDigit() }) "subjectId" else "detailPath"
        val url = "$host$path?$param=$id"

        val response = client.newCall(GET(url, getApiHeaders(url, isDetails = true))).execute()
        val (xUser, respUrl, body) = response.use { resp ->
            Triple(resp.header("x-user"), resp.request.url.toString(), resp.body.string())
        }

        val headerToken = xUser?.let { runCatching { json.parseToJsonElement(it).obj?.get("token")?.str }.getOrNull() }
        saveToken(headerToken)

        val cached = getCachedDetails(id)
        var fetchedToken = headerToken
        val jsonRes = cached ?: if (!body.trim().startsWith("{")) {
            val result = safeGetJsonWithHeaders("/wefeed-mobile-bff/subject-api/get?subjectId=$id", token = headerToken, isDetails = true)
            result?.second?.get("x-user")
                ?.let { runCatching { json.parseToJsonElement(it).obj?.get("token")?.str }.getOrNull() }
                ?.also {
                    fetchedToken = it
                    saveToken(it)
                }
            result?.first
        } else {
            json.parseToJsonElement(body).also { putCachedDetails(id, it) }
        }

        val updatedAnime = if (fetchDetails) {
            val data = jsonRes?.obj?.get("data")?.obj ?: throw Exception("Details not found")
            val subject = data["subject"]?.obj ?: data
            val sid = subject["subjectId"]?.str ?: data["subjectId"]?.str ?: id
            val dp = subject["detailPath"]?.str
                ?: subject["detailUrl"]?.str?.substringAfterLast("/")?.substringBefore("?")
                ?: data["detailPath"]?.str
                ?: data["detailUrl"]?.str?.substringAfterLast("/")?.substringBefore("?")
                ?: ""

            SAnime.create().apply {
                title = subject["title"]?.str ?: anime.title
                description = subject["description"]?.str
                genre = subject["genre"]?.str
                author = subject["countryName"]?.str
                this.url = if (dp.isNotBlank()) "/movies/$sid|$dp" else "/movies/$sid"
                status = SAnime.UNKNOWN
                initialized = true
            }
        } else {
            anime
        }

        val updatedEpisodes = if (fetchEpisodes) {
            val parsed = parseEpisodeListFromJson(jsonRes, id, detailFallback, fetchedToken)
            enrichEpisodes(parsed, updatedAnime.title.ifBlank { anime.title })
        } else {
            episodes
        }

        SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    override val hasRelatedAnime = true
    override val relatedAnimeBySearch = false

    override suspend fun fetchRelatedAnime(anime: SAnime): List<Related> = withContext(Dispatchers.IO) {
        val id = anime.url.substringAfterLast("/").substringBefore("|")
        val subDomain = "https://movieboxhd.net"
        val url = "$subDomain/wefeed-h5api-bff/subject/detail-rec?subjectId=$id&page=1&perPage=12"
        val h5Headers = super.headersBuilder()
            .set("Origin", subDomain)
            .set("Referer", "$subDomain/")
            .set("Accept", "application/json")
            .set("x-client-info", """{"timezone":"Asia/Calcutta"}""")
            .set("x-request-lang", "en")
            .build()
        val related = client.newCall(GET(url, h5Headers)).execute().use { response ->
            val currentId = response.request.url.queryParameter("subjectId")
            val data = parseDataObject(response) ?: return@use emptyList()
            parseSubjectListPage(data).animes.filterNot {
                currentId != null && it.url.substringAfterLast("/").substringBefore("|") == currentId
            }
        }
        listOfNotNull(related.takeIf { it.isNotEmpty() }?.let { Related("Recommended", it) })
    }

    private suspend fun enrichEpisodes(episodes: List<SEpisode>, showTitle: String): List<SEpisode> {
        val showThumbnails = preferences.getBoolean(PREF_THUMBNAILS_KEY, PREF_THUMBNAILS_DEFAULT)
        if (showTitle.isBlank() || episodes.isEmpty()) return episodes

        // 1. Single movie enrichment
        if (episodes.size == 1 && episodes[0].name.startsWith("Play Movie")) {
            val movieMeta = try {
                metadataFetcher.fetchMovieMetadata(showTitle)
            } catch (_: Exception) {
                null
            }
            if (movieMeta != null) {
                val ep = episodes[0]
                if (!movieMeta.description.isNullOrBlank()) {
                    ep.summary = movieMeta.description
                }
                if (showThumbnails && !movieMeta.thumbnailUrl.isNullOrBlank()) {
                    ep.preview_url = movieMeta.thumbnailUrl
                }
            }
            return episodes
        }

        // 2. TV Series enrichment
        val seasons = episodes.mapNotNull {
            val se = it.url.substringBefore("|").toIntOrNull()
            if (se != null && se > 0) se else null
        }.distinct()

        val metaMap = mutableMapOf<Pair<Int, Int>, EpisodeMetadataFetcher.EpisodeMetadata>()
        for (seNum in seasons) {
            try {
                val sMeta = metadataFetcher.fetchMedia(showTitle, season = seNum, isTv = true)
                sMeta.forEach { (epNum, meta) ->
                    metaMap[Pair(seNum, epNum)] = meta
                }
            } catch (_: Exception) {}
        }

        episodes.forEach { ep ->
            val parts = ep.url.split("|")
            val seNum = parts.getOrNull(0)?.toIntOrNull() ?: 1
            val epNum = parts.getOrNull(1)?.toIntOrNull() ?: ep.episode_number.toInt()
            val metaEp = metaMap[Pair(seNum, epNum)] ?: return@forEach

            if (!metaEp.title.isNullOrBlank()) {
                ep.name = "Season $seNum - Episode $epNum - ${metaEp.title}"
            }
            if (!metaEp.description.isNullOrBlank()) {
                ep.summary = metaEp.description
            }
            if (showThumbnails && !metaEp.thumbnailUrl.isNullOrBlank()) {
                ep.preview_url = metaEp.thumbnailUrl
            }
            val date = parseDate(metaEp.airdate)
            if (date > 0L) {
                ep.date_upload = date
            }
        }

        return episodes
    }

    private fun parseEpisodeListFromJson(
        jsonRes: JsonElement?,
        mainSubjectIdFallback: String,
        fallbackDp: String,
        token: String?,
    ): List<SEpisode> {
        val data = jsonRes?.obj?.get("data")?.obj ?: return emptyList()
        val subjectObj = data["subject"]?.obj ?: data
        val mainSubjectId = subjectObj["subjectId"]?.str
            ?: data["subjectId"]?.str ?: mainSubjectIdFallback
        val dp = fallbackDp.takeIf { it.isNotBlank() && !it.all { c -> c.isDigit() } } ?: ""
        val detailPath = subjectObj["detailPath"]?.str
            ?: subjectObj["detailUrl"]?.str?.substringAfterLast("/")?.substringBefore("?")
            ?: data["detailPath"]?.str
            ?: data["detailUrl"]?.str?.substringAfterLast("/")?.substringBefore("?")
            ?: dp

        if (detailPath.isNotBlank()) {
            detailPathCache[mainSubjectId] = detailPath
        }

        val dubsArray = subjectObj["dubs"]?.arr ?: data["dubs"]?.arr
        val mainDubItem = dubsArray?.find { it.obj?.get("subjectId")?.str == mainSubjectId }?.obj
        val mainTitle = subjectObj["title"]?.str ?: data["title"]?.str ?: ""
        val mainLang = mainDubItem?.get("lanName")?.str
            ?: subjectObj["lanName"]?.str
            ?: data["language"]?.str?.ifBlank { null }
            ?: run {
                val bracketTag = "\\[(.*?)\\]".toRegex().find(mainTitle)?.groupValues?.get(1)?.trim()
                if (!bracketTag.isNullOrBlank()) "$bracketTag dub" else "Original"
            }

        val storedMainLang = if (detailPath.isNotBlank()) "$mainLang^$detailPath" else mainLang
        val allIds = mutableListOf<Pair<String, String>>()
        allIds.add(Pair(mainSubjectId, storedMainLang))

        dubsArray?.forEach {
            val sid = it.obj?.get("subjectId")?.str ?: return@forEach
            val lang = it.obj?.get("lanName")?.str ?: "Unknown"
            val dubDp = it.obj?.get("detailPath")?.str
                ?: it.obj?.get("detailUrl")?.str?.substringAfterLast("/")?.substringBefore("?")
                ?: ""
            if (dubDp.isNotBlank()) {
                detailPathCache[sid] = dubDp
            }
            val storedLang = if (dubDp.isNotBlank()) "$lang^$dubDp" else lang
            if (allIds.none { p -> p.first == sid }) allIds.add(Pair(sid, storedLang))
        }

        // Mobile subject-api/get filters out regional dubs and omits detailPath.
        // Best-effort merge from H5 detail when enabled (or when H5 API mode is active);
        // on error/rate-limit keep the mobile list.
        val useH5DubList = isH5Mode() || (preferences.getString(PREF_DUB_SOURCE_KEY, PREF_DUB_SOURCE_DEFAULT) ?: PREF_DUB_SOURCE_DEFAULT) == "h5"
        if (useH5DubList) {
            runCatching {
                val h5Url = "https://movieboxhd.net/wefeed-h5api-bff/detail?subjectId=$mainSubjectId"
                val h5Headers = super.headersBuilder()
                    .set("Origin", "https://movieboxhd.net")
                    .set("Referer", "https://movieboxhd.net/")
                    .set("Accept", "application/json")
                    .build()
                val h5Body = rawH5Get(h5Url, h5Headers).trim()
                if (h5Body.startsWith("{")) {
                    val h5Data = json.parseToJsonElement(h5Body).obj?.get("data")?.obj
                    val h5Subject = h5Data?.get("subject")?.obj ?: h5Data
                    val h5MainDp = h5Subject?.get("detailPath")?.str
                        ?: h5Subject?.get("detailUrl")?.str?.substringAfterLast("/")?.substringBefore("?")
                        ?: ""
                    if (h5MainDp.isNotBlank() && detailPathCache[mainSubjectId].isNullOrBlank()) {
                        detailPathCache[mainSubjectId] = h5MainDp
                    }
                    val h5Dubs = h5Subject?.get("dubs")?.arr ?: h5Data?.get("dubs")?.arr
                    h5Dubs?.forEach { dubEl ->
                        val dubObj = dubEl.obj ?: return@forEach
                        val sid = dubObj["subjectId"]?.str ?: return@forEach
                        val lang = dubObj["lanName"]?.str ?: "Unknown"
                        val dubDp = dubObj["detailPath"]?.str
                            ?: dubObj["detailUrl"]?.str?.substringAfterLast("/")?.substringBefore("?")
                            ?: ""
                        if (dubDp.isNotBlank()) {
                            detailPathCache[sid] = dubDp
                        }
                        val existingIdx = allIds.indexOfFirst { p -> p.first == sid }
                        if (existingIdx >= 0) {
                            val existing = allIds[existingIdx]
                            if (dubDp.isNotBlank() && !existing.second.contains("^")) {
                                allIds[existingIdx] = Pair(sid, "${existing.second}^$dubDp")
                            }
                        } else {
                            val storedLang = if (dubDp.isNotBlank()) "$lang^$dubDp" else lang
                            allIds.add(Pair(sid, storedLang))
                        }
                    }
                }
            }
        }

        val episodes = mutableListOf<SEpisode>()
        val seasonsMap = mutableMapOf<Int, MutableSet<Int>>()

        val seasonsRes = safeGetJsonWithHeaders("/wefeed-mobile-bff/subject-api/season-info/v2?subjectId=$mainSubjectId", token = token, isDetails = true)?.first
        val seasonsData = seasonsRes?.obj?.get("data")?.obj ?: seasonsRes?.obj ?: data
        val resource = seasonsData["resource"]?.obj ?: seasonsData
        var seasons = resource["seasons"]?.arr ?: seasonsData["seasons"]?.arr

        if (seasons.isNullOrEmpty() && allIds.size > 1) {
            for ((sid, _) in allIds.drop(1)) {
                val fallbackRes = safeGetJsonWithHeaders("/wefeed-mobile-bff/subject-api/season-info/v2?subjectId=$sid", token = token, isDetails = true)?.first
                val fbData = fallbackRes?.obj?.get("data")?.obj ?: fallbackRes?.obj
                val fbResource = fbData?.get("resource")?.obj ?: fbData
                val fbSeasons = fbResource?.get("seasons")?.arr ?: fbData?.get("seasons")?.arr
                if (!fbSeasons.isNullOrEmpty()) {
                    seasons = fbSeasons
                    break
                }
            }
        }

        seasons?.forEach { seasonEl ->
            val season = seasonEl.obj ?: return@forEach
            val seNum = season["se"]?.jsonPrimitive?.intOrNull ?: 1
            val allEpRaw = season["allEp"]?.str.orEmpty()
            val maxEp = if (allEpRaw.isNotBlank()) allEpRaw.split(",").filter { it.isNotBlank() }.size else season["maxEp"]?.jsonPrimitive?.intOrNull ?: 1
            val epSet = seasonsMap.getOrPut(seNum) { mutableSetOf() }
            if (maxEp > 0) {
                for (i in 1..maxEp) epSet.add(i)
            }
        }

        val defaultSummary = data["subject"]?.obj?.get("description")?.str
            ?: data["description"]?.str
            ?: data["subject"]?.obj?.get("brief")?.str
            ?: data["brief"]?.str

        val defaultThumbnail = data["subject"]?.obj?.get("cover")?.obj?.get("url")?.str
            ?: data["cover"]?.obj?.get("url")?.str
            ?: data["stills"]?.arr?.firstOrNull()?.obj?.get("url")?.str
            ?: data["subject"]?.obj?.get("stills")?.arr?.firstOrNull()?.obj?.get("url")?.str

        val showThumbnails = preferences.getBoolean(PREF_THUMBNAILS_KEY, PREF_THUMBNAILS_DEFAULT)
        val idsString = allIds.joinToString("~~") { "${it.first}:${it.second}" }
        seasonsMap.forEach { (seNum, epSet) ->
            epSet.sorted().forEach { epNum ->
                episodes.add(
                    SEpisode.create().apply {
                        name = "Season $seNum - Episode $epNum"
                        episode_number = epNum.toFloat()
                        url = "$seNum|$epNum|$idsString|$detailPath"
                        date_upload = System.currentTimeMillis()
                    },
                )
            }
        }

        return if (episodes.isNotEmpty()) {
            episodes.reversed()
        } else {
            listOf(
                SEpisode.create().apply {
                    name = "Play Movie"
                    episode_number = 1f
                    url = "0|0|$idsString|$detailPath"
                    date_upload = System.currentTimeMillis()
                    if (!defaultSummary.isNullOrBlank()) {
                        summary = defaultSummary
                    }
                    if (showThumbnails && !defaultThumbnail.isNullOrBlank()) {
                        preview_url = defaultThumbnail
                    }
                },
            )
        }
    }

    private fun parseDate(dateStr: String?): Long {
        if (dateStr.isNullOrBlank()) return 0L
        return try {
            java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("UTC")
            }.parse(dateStr)?.time ?: 0L
        } catch (_: Exception) {
            try {
                java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("UTC")
                }.parse(dateStr)?.time ?: 0L
            } catch (_: Exception) {
                try {
                    java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply {
                        timeZone = java.util.TimeZone.getTimeZone("UTC")
                    }.parse(dateStr)?.time ?: 0L
                } catch (_: Exception) {
                    0L
                }
            }
        }
    }

    private fun getLangSuffix(lang: String): String {
        val cleanLang = when {
            lang.contains("original", ignoreCase = true) -> "Original"

            lang.contains("sub", ignoreCase = true) -> {
                val base = lang.replace("(?i)sub(bed)?".toRegex(), "").trim()
                if (base.isNotBlank()) "$base Sub" else "Sub"
            }

            lang.contains("dub", ignoreCase = true) -> {
                val base = lang.replace("(?i)dub(bed)?".toRegex(), "").trim()
                if (base.isNotBlank()) "$base Dub" else "Dub"
            }

            else -> lang.trim()
        }
        return if (cleanLang.isNotBlank()) " - $cleanLang" else ""
    }

    private suspend fun getDetailPathForSubject(sid: String): String {
        detailPathCache[sid]?.let { return it }

        // 1. Try movieboxhd.net H5 detail
        try {
            val url = "https://movieboxhd.net/wefeed-h5api-bff/detail?subjectId=$sid"
            val headers = super.headersBuilder()
                .set("Origin", "https://movieboxhd.net")
                .set("Referer", "https://movieboxhd.net/")
                .set("Accept", "application/json")
                .build()
            val body = rawH5Get(url, headers)
            val root = json.parseToJsonElement(body).obj
            val dataObj = root?.get("data")?.obj
            val sObj = dataObj?.get("subject")?.obj ?: dataObj
            val dp = sObj?.get("detailPath")?.str
                ?: sObj?.get("detailUrl")?.str?.substringAfterLast("/")?.substringBefore("?")
            if (!dp.isNullOrBlank()) {
                detailPathCache[sid] = dp
                return dp
            }
        } catch (_: Exception) {}

        // 2. Fallback to mobile BFF
        try {
            val detailsJson = safeGetJsonWithHeaders("/wefeed-mobile-bff/subject-api/get?subjectId=$sid", isDetails = true)?.first
            val sObj = detailsJson?.obj?.get("data")?.obj?.let { it["subject"]?.obj ?: it }
            val dp = sObj?.get("detailPath")?.str
                ?: sObj?.get("detailUrl")?.str?.substringAfterLast("/")?.substringBefore("?")
            if (!dp.isNullOrBlank()) {
                detailPathCache[sid] = dp
                return dp
            }
        } catch (_: Exception) {}

        return ""
    }

    private suspend fun addH5Videos(
        elements: JsonArray?,
        formatTag: String,
        subDomain: String,
        activeDetailPath: String,
        sid: String,
        se: String,
        ep: String,
        langSuffix: String,
        captionCache: MutableMap<String, List<Track>>,
        videos: MutableList<Video>,
        fullReferer: Boolean,
    ) {
        elements?.forEach { streamEl ->
            val s = streamEl.obj ?: return@forEach
            val streamUrl = s["url"]?.str ?: return@forEach
            if (streamUrl.isBlank() ||
                streamUrl.startsWith("magnet:") ||
                streamUrl.contains("b164fbfb43477929") ||
                streamUrl.contains("macdn.aoneroom.com/other/")
            ) {
                return@forEach
            }
            val res = s["resolutions"]?.str ?: "Auto"
            val streamId = s["id"]?.str ?: ""
            val signCookie = s["signCookie"]?.str?.trim()?.trimEnd(';')
            val signHeaderKey = s["signHeaderKey"]?.str?.ifBlank { "X-MB-Token" } ?: "X-MB-Token"

            val headers = Headers.Builder()
                .apply {
                    if (fullReferer) {
                        add("Origin", subDomain)
                        add("Referer", "$subDomain/movies/$activeDetailPath?id=$sid&type=/movie/detail&detailSe=&detailEp=&lang=en")
                    } else {
                        add("Referer", "$subDomain/")
                    }
                }
                .add("User-Agent", movieboxAppUa)
                .apply {
                    if (!signCookie.isNullOrBlank()) {
                        add(signHeaderKey, signCookie)
                        add("Cookie", signCookie)
                    }
                }
                .build()

            val subTracks = mutableListOf<Track>()
            if (streamId.isNotBlank()) {
                val resId = s["resourceId"]?.str
                val capKey = "$streamId|${resId.orEmpty()}"
                val cachedCaps = captionCache[capKey] ?: fetchExternalCaptions(sid, streamId, se, ep, resId).also {
                    captionCache[capKey] = it
                }
                subTracks.addAll(cachedCaps)
            }
            val distinctSubs = subTracks.distinctBy { it.url }

            res.split(",").forEach { r ->
                val cleanRes = r.trim()
                val resInt = cleanRes.toIntOrNull()
                videos.add(
                    Video(
                        videoUrl = streamUrl,
                        videoTitle = "$cleanRes ($formatTag$langSuffix)",
                        headers = headers,
                        resolution = resInt,
                        subtitleTracks = distinctSubs,
                    ),
                )
            }
        }
    }

    private suspend fun fetchTvBffPlayback(
        sid: String,
        se: String,
        ep: String,
        lang: String,
        captionCache: MutableMap<String, List<Track>>,
    ): List<Video> {
        // v1 is used instead of v2 because v1 returns the accurate
        // per-resolution URLs; v2 can repeat the 480p URL for 1080p.
        val url = "$tvBffHost/wefeed-tv-bff/subject/play-info" +
            "?subjectId=$sid&se=$se&ep=$ep&vipLevel=1&host=tv.aoneroom.com"
        val body = try {
            val request = GET(url, getApiHeaders(url, isPlayback = true, forceNoToken = true))
            val text = client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    ""
                } else {
                    response.body.string().trim()
                }
            }
            if (!text.startsWith("{")) return emptyList()
            text
        } catch (_: Exception) {
            return emptyList()
        }

        val dataObj = runCatching {
            json.parseToJsonElement(body).obj?.get("data")?.obj
        }.getOrNull() ?: return emptyList()

        val enableDash = preferences.getBoolean(PREF_ENABLE_DASH_KEY, PREF_ENABLE_DASH_DEFAULT)
        val langSuffix = getLangSuffix(lang)
        val videos = mutableListOf<Video>()

        fun isDecoy(streamUrl: String, duration: Int): Boolean = streamUrl.isBlank() ||
            streamUrl.startsWith("magnet:") ||
            streamUrl.contains("macdn.aoneroom.com/other/") ||
            streamUrl.contains("b164fbfb43477929") ||
            duration in 1..119

        // Captions are keyed by resourceId but identical across resolutions,
        // so resolve them once for the first resource and reuse.
        val firstResourceId = dataObj["resources"]?.arr
            ?.firstNotNullOfOrNull { it.obj?.get("resourceId")?.str?.takeIf { id -> id.isNotBlank() } }
            ?: dataObj["streams"]?.arr
                ?.firstNotNullOfOrNull { it.obj?.get("resourceId")?.str?.takeIf { id -> id.isNotBlank() } }
        val captionTracks = if (firstResourceId != null) {
            val capKey = "tv|$firstResourceId"
            captionCache[capKey] ?: fetchExternalCaptions(sid, "", se, ep, firstResourceId).also {
                captionCache[capKey] = it
            }
        } else {
            emptyList<Track>()
        }.distinctBy { it.url }

        val resourceHeaders = Headers.Builder()
            .add("User-Agent", movieboxAppUa)
            .build()

        dataObj["resources"]?.arr?.forEach { element ->
            val obj = element.obj ?: return@forEach
            val rawUrl = obj["url"]?.str ?: return@forEach
            val duration = obj["duration"]?.jsonPrimitive?.intOrNull ?: 0
            if (isDecoy(rawUrl, duration)) return@forEach

            val resLabel = obj["resolution"]?.str?.ifBlank { null } ?: "Auto"
            val resInt = resLabel.filter { it.isDigit() }.toIntOrNull()
            val codec = obj["codec"]?.str ?: obj["codecName"]?.str
            val formatTag = when {
                rawUrl.contains(".m3u8") -> "HLS"
                rawUrl.endsWith(".mpd") || rawUrl.contains("/dash/") -> "DASH"
                else -> "MP4"
            }
            videos.add(
                Video(
                    videoUrl = rawUrl,
                    videoTitle = buildString {
                        append(resLabel)
                        append(" (")
                        append(formatTag)
                        append(langSuffix)
                        if (!codec.isNullOrBlank()) append(" $codec")
                        append(')')
                    },
                    headers = resourceHeaders,
                    resolution = resInt,
                    subtitleTracks = captionTracks,
                ),
            )
        }

        dataObj["streams"]?.arr?.forEach { element ->
            val obj = element.obj ?: return@forEach
            val rawUrl = obj["url"]?.str ?: return@forEach
            val duration = obj["duration"]?.jsonPrimitive?.intOrNull ?: 0
            val signCookie = obj["signCookie"]?.str?.trim()?.trimEnd(';')
            val resolvedUrl = extractRealStreamUrl(rawUrl, signCookie)
            if (isDecoy(resolvedUrl, duration)) return@forEach

            val isDash = resolvedUrl.endsWith(".mpd") || resolvedUrl.contains("/dash/")
            if (isDash && !enableDash) return@forEach
            val formatTag = when {
                isDash -> "DASH"
                resolvedUrl.contains(".m3u8") -> "HLS"
                else -> "MP4"
            }
            val signHeaderKey = obj["signHeaderKey"]?.str?.ifBlank { "X-MB-Token" } ?: "X-MB-Token"
            val headers = Headers.Builder()
                .add("User-Agent", movieboxAppUa)
                .apply {
                    if (!signCookie.isNullOrBlank()) {
                        add(signHeaderKey, signCookie)
                        add("Cookie", signCookie)
                    }
                }
                .build()
            val resolutions = obj["resolutions"]?.str
                ?.split(",")
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.takeIf { it.isNotEmpty() }
                ?: listOf("Auto")
            resolutions.forEach { resolution ->
                videos.add(
                    Video(
                        videoUrl = resolvedUrl,
                        videoTitle = "$resolution ($formatTag$langSuffix)",
                        headers = headers,
                        resolution = resolution.filter { it.isDigit() }.toIntOrNull(),
                        subtitleTracks = captionTracks,
                    ),
                )
            }
        }

        return videos
    }

    private suspend fun fetchMobilePlayInfoVideos(
        sid: String,
        lang: String,
        se: String,
        ep: String,
        captionCache: MutableMap<String, List<Track>>,
    ): List<Video> {
        val enableDash = preferences.getBoolean(PREF_ENABLE_DASH_KEY, PREF_ENABLE_DASH_DEFAULT)
        val playUrl = "/wefeed-mobile-bff/subject-api/play-info/v2?subjectId=$sid&se=$se&ep=$ep"
        val jsonRes = safeGetJsonWithHeaders(playUrl, isPlayback = true)?.first ?: return emptyList()
        val dataObj = jsonRes.obj?.get("data")?.obj ?: return emptyList()
        val internalSubs = parseCaptionTracks(dataObj)
        val videos = mutableListOf<Video>()

        dataObj["streams"]?.arr?.forEach { stream ->
            val obj = stream.obj ?: return@forEach
            val rawUrl = obj["url"]?.str ?: return@forEach
            val signCookie = obj["signCookie"]?.str
            val cleanCookie = signCookie?.trim()?.trimEnd(';')
            val resolvedUrl = extractRealStreamUrl(rawUrl, cleanCookie)
            if (resolvedUrl.startsWith("magnet:") ||
                resolvedUrl.contains("b164fbfb43477929") ||
                resolvedUrl.contains("macdn.aoneroom.com/other/")
            ) {
                return@forEach
            }

            val res = obj["resolutions"]?.str ?: "Auto"
            val streamId = obj["id"]?.str ?: ""
            val headers = Headers.Builder()
                .add("User-Agent", movieboxAppUa)
                .apply { if (!cleanCookie.isNullOrBlank()) add("Cookie", cleanCookie) }
                .build()

            val subtitleTracks = mutableListOf<Track>()
            subtitleTracks.addAll(internalSubs)
            subtitleTracks.addAll(parseCaptionTracks(obj))
            if (streamId.isNotBlank()) {
                val dataResourceId = dataObj["resourceId"]?.str
                val resId = obj["resourceId"]?.str ?: dataResourceId
                val capKey = "$streamId|${resId.orEmpty()}"
                val cachedCaps = captionCache[capKey] ?: fetchExternalCaptions(sid, streamId, se, ep, resId).also {
                    captionCache[capKey] = it
                }
                subtitleTracks.addAll(cachedCaps)
            }
            val distinctSubs = subtitleTracks.distinctBy { it.url }

            val isDash = resolvedUrl.endsWith(".mpd") || resolvedUrl.contains("/dash/")
            if (isDash && !enableDash) return@forEach
            val formatTag = if (isDash) "DASH" else "MP4"
            val langSuffix = getLangSuffix(lang)
            res.split(",").forEach { r ->
                val cleanRes = r.trim()
                val resInt = cleanRes.toIntOrNull()
                videos.add(
                    Video(
                        videoUrl = resolvedUrl,
                        videoTitle = "$cleanRes ($formatTag$langSuffix)",
                        headers = headers,
                        resolution = resInt,
                        subtitleTracks = distinctSubs,
                    ),
                )
            }
        }
        return videos
    }

    private suspend fun fetchVideosForSubject(sid: String, lang: String, se: String, ep: String, detailPath: String = ""): List<Video> {
        val enableDash = preferences.getBoolean(PREF_ENABLE_DASH_KEY, PREF_ENABLE_DASH_DEFAULT)
        val videos = mutableListOf<Video>()
        val captionCache = HashMap<String, List<Track>>()

        // 1. TV BFF (MP4 default) first; only query Mobile play-info/v2 when
        // DASH streams are enabled or TV BFF returned no playable videos.
        // Both use the legacy playback version_code (50020132) and the
        // certificate-salted X-Client-Build header.
        val nativeVideos = fetchTvBffPlayback(sid, se, ep, lang, captionCache)
        val mobileVideos = if (enableDash || nativeVideos.isEmpty()) {
            fetchMobilePlayInfoVideos(sid, lang, se, ep, captionCache)
        } else {
            emptyList()
        }
        val combinedVideos = (nativeVideos + mobileVideos).distinctBy { it.videoUrl to it.videoTitle }
        if (combinedVideos.isNotEmpty()) return combinedVideos

        var activeDetailPath = detailPath.trim()

        if (activeDetailPath.isBlank()) {
            activeDetailPath = getDetailPathForSubject(sid)
        }

        // 2. Try web/H5 play endpoint on movieboxhd.net (serves real full streams
        // as a last-resort fallback)
        if (activeDetailPath.isNotBlank()) {
            val subDomain = "https://movieboxhd.net"
            val mbUrl = "$subDomain/wefeed-h5api-bff/subject/play?subjectId=$sid&se=$se&ep=$ep&detailPath=$activeDetailPath&streamSignType=1&supportCodecs%5Bhevc%5D=1&supportCodecs%5Bh264%5D=1"
            val token = bearerToken?.takeIf { isTokenValid(it) }
                ?: preferences.getString("moviebox_bearer_token", null)?.takeIf { isTokenValid(it) }
                ?: ""
            // H5 endpoints reject requests that still carry the default
            // moviebox.ph Referer from headersBuilder(); set (not add) these
            // headers so only the H5 origin is sent. rawH5Get supplies the
            // x-fetc-url and x-fetch-thief trailing UTF-8 NBSP bytes that
            // OkHttp would reject; without x-fetch-thief the API returns a
            // decoy video.
            val mbHeaders = super.headersBuilder()
                .set("Origin", subDomain)
                .set("Referer", "$subDomain/movies/$activeDetailPath?id=$sid&type=/movie/detail&detailSe=&detailEp=&lang=en")
                .set("Accept", "application/json")
                .set("x-client-info", """{"timezone":"Asia/Calcutta"}""")
                .set("x-request-lang", "en")
                .set("x-vip-restrict", "0")
                .set("x-no-high-risk-restrict", "0")
                .set("x-source", "")
                .apply {
                    if (token.isNotBlank()) set("Authorization", "Bearer $token")
                }
                .build()

            try {
                val respBody = rawH5Get(mbUrl, mbHeaders)
                if (respBody.trim().startsWith("{")) {
                    val root = json.parseToJsonElement(respBody).obj
                    val dataObj = root?.get("data")?.obj
                    val streams = dataObj?.get("streams")?.arr
                    val hls = dataObj?.get("hls")?.arr
                    val dash = dataObj?.get("dash")?.arr

                    val langSuffix = getLangSuffix(lang)
                    addH5Videos(streams, "MP4", subDomain, activeDetailPath, sid, se, ep, langSuffix, captionCache, videos, fullReferer = false)
                    addH5Videos(hls, "HLS", subDomain, activeDetailPath, sid, se, ep, langSuffix, captionCache, videos, fullReferer = true)
                    if (enableDash || (streams.isNullOrEmpty() && hls.isNullOrEmpty())) {
                        addH5Videos(dash, "DASH", subDomain, activeDetailPath, sid, se, ep, langSuffix, captionCache, videos, fullReferer = true)
                    }
                }
            } catch (_: Exception) {
                // Ignore and fall back to resourceDetectors below
            }
        }

        if (videos.isNotEmpty()) return videos

        // 3. Fallback to resourceDetectors
        if (videos.isEmpty()) {
            videos.addAll(fetchDetectorFallbackVideos(sid, lang))
        }
        return videos
    }

    private fun fetchDetectorFallbackVideos(sid: String, lang: String): List<Video> {
        val enableDash = preferences.getBoolean(PREF_ENABLE_DASH_KEY, PREF_ENABLE_DASH_DEFAULT)
        val jsonRes = safeGetJsonWithHeaders("/wefeed-mobile-bff/subject-api/get?subjectId=$sid", isDetails = true)
            ?: return emptyList()
        val dataObj = jsonRes.first.obj?.get("data")?.obj
        val detectors = dataObj?.get("resourceDetectors")?.arr ?: return emptyList()

        val videos = mutableListOf<Video>()
        val langSuffix = getLangSuffix(lang)

        val fallbackHeaders = Headers.Builder()
            .add("User-Agent", movieboxAppUa)
            .build()

        detectors.forEach { detectorEl ->
            val detector = detectorEl.obj ?: return@forEach
            val detectorSubs = parseCaptionTracks(detector)
            detector["resolutionList"]?.arr?.forEach { videoEl ->
                val obj = videoEl.obj ?: return@forEach
                val link = obj["resourceLink"]?.str ?: return@forEach
                if (link.startsWith("magnet:")) return@forEach
                if (link.contains("b164fbfb43477929") ||
                    link.contains("macdn.aoneroom.com/other/")
                ) {
                    return@forEach
                }

                val isDash = link.contains("/dash/") || link.endsWith(".mpd")
                if (isDash && !enableDash) return@forEach
                val resLabel = obj["resolution"]?.str ?: "Auto"
                val resInt = resLabel.filter { it.isDigit() }.toIntOrNull()
                val formatTag = if (isDash) "DASH" else "MP4"
                val subtitleTracks = (detectorSubs + parseCaptionTracks(obj)).distinctBy { it.url }
                videos.add(
                    Video(
                        videoUrl = link,
                        videoTitle = "$resLabel ($formatTag$langSuffix)",
                        headers = fallbackHeaders,
                        resolution = resInt,
                        subtitleTracks = subtitleTracks,
                    ),
                )
            }
        }
        return videos
    }

    private fun parseCaptionTracks(dataObj: JsonObject?): List<Track> {
        if (dataObj == null) return emptyList()
        val keys = listOf("subTitleList", "subtitleList", "subtitles", "captions", "extCaptions", "extcaptions", "captionList")
        for (key in keys) {
            val arr = dataObj[key]?.arr ?: continue
            if (arr.isEmpty()) continue
            val tracks = arr.mapNotNull { cap ->
                val capObj = cap.obj ?: return@mapNotNull null
                val capUrl = capObj["url"]?.str?.ifBlank { capObj["file"]?.str }
                    ?: capObj["src"]?.str ?: return@mapNotNull null
                if (capUrl.isBlank()) return@mapNotNull null
                val label = capObj["lanName"]?.str
                    ?: capObj["language"]?.str
                    ?: capObj["lang"]?.str
                    ?: capObj["name"]?.str
                    ?: capObj["label"]?.str
                    ?: capObj["title"]?.str
                    ?: "Unknown"
                Track(url = capUrl, lang = label)
            }
            if (tracks.isNotEmpty()) return tracks
        }
        return emptyList()
    }

    private fun fetchExternalCaptions(sid: String, streamId: String, se: String, ep: String, resourceId: String?): List<Track> {
        if (streamId.isNotBlank()) {
            val streamCapPath = "/wefeed-mobile-bff/subject-api/get-stream-captions?subjectId=$sid&streamId=$streamId"
            val tracks = runCatching {
                safeGetJsonWithHeaders(streamCapPath, isPlayback = true)?.first?.obj?.get("data")?.obj
            }.getOrNull()?.let { parseCaptionTracks(it) } ?: emptyList()
            if (tracks.isNotEmpty()) return tracks
        }

        if (resourceId.isNullOrBlank()) return emptyList()

        val extPaths = listOf(
            "/wefeed-mobile-bff/subject-api/get-ext-captions?subjectId=$sid&resourceId=$resourceId&episode=$ep",
            "/wefeed-mobile-bff/subject-api/get-ext-captions?subjectId=$sid&resourceId=$resourceId&se=$se&ep=$ep",
        )
        for (path in extPaths) {
            val tracks = runCatching {
                safeGetJsonWithHeaders(path, isPlayback = true)?.first?.obj?.get("data")?.obj
            }.getOrNull()?.let { parseCaptionTracks(it) } ?: emptyList()
            if (tracks.isNotEmpty()) return tracks
        }
        return emptyList()
    }

    private val blockedKeywords = listOf(
        "mma", "ufc", "wrestling", "boxing", "kickboxing", "muay thai", "rizin", "nfc", "highlights",
        "esports", "e-sports", "gaming", "gameplay", "pubg", "free fire", "dota", "league of legends", "valorant", "fifa", "fc 24", "roblox", "minecraft",
        "dj mix", "mixtape", "mashup", "remix", "song", "lyrics", "audio porn", "massage", "therapist",
    )

    private fun isAllowedSubject(subject: JsonObject): Boolean {
        val title = subject["title"]?.str?.lowercase() ?: ""
        val type = subject["subjectType"]?.jsonPrimitive?.intOrNull ?: 1
        if (blockedKeywords.any { title.contains(it) }) return false
        if (type != 1 && type != 2 && type != 100) return false
        return true
    }

    private fun parseSubjectListPage(data: JsonObject): AnimesPage {
        val items = data["subjectList"]?.arr ?: data["items"]?.arr ?: data["subjects"]?.arr ?: data["results"]?.arr?.mapNotNull { it.obj?.get("subjects")?.arr }?.flatten() ?: return AnimesPage(emptyList(), false)
        val animes = (items as List<JsonElement>).mapNotNull { item ->
            val obj = item.obj ?: return@mapNotNull null
            val subject = obj["subject"]?.obj ?: obj
            if (!isAllowedSubject(subject)) return@mapNotNull null
            val id = subject["subjectId"]?.str ?: subject["id"]?.str ?: return@mapNotNull null
            val rating = subject["imdbRatingValue"]?.str ?: ""
            val corner = subject["corner"]?.str ?: ""
            val detailPath = subject["detailPath"]?.str
                ?: subject["detailUrl"]?.str?.substringAfterLast("/")?.substringBefore("?")
                ?: ""
            SAnime.create().apply {
                title = subject["title"]?.str ?: ""
                url = if (detailPath.isNotBlank()) "/movies/$id|$detailPath" else "/movies/$id"
                thumbnail_url = subject["cover"]?.obj?.get("url")?.str
                status = if (rating.isNotBlank()) SAnime.COMPLETED else SAnime.UNKNOWN
                author = if (corner.isNotBlank()) "[$corner] $rating" else rating
            }
        }
        val pager = data["pager"]?.obj
        val currentPage = pager?.get("page")?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 1
        val perPage = pager?.get("perPage")?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 20
        val totalCount = pager?.get("totalCount")?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
        val nextPage = pager?.get("nextPage")?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: currentPage
        val hasMore = animes.isNotEmpty() && (
            pager?.get("hasMore")?.jsonPrimitive?.booleanOrNull == true ||
                animes.size >= perPage ||
                totalCount > currentPage * perPage ||
                nextPage > currentPage
            )
        return AnimesPage(animes, hasMore)
    }

    private val JsonElement?.obj get() = this as? JsonObject
    private val JsonElement?.arr get() = this as? JsonArray
    private val JsonElement?.str get() = (this as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
    private val JsonElement?.bool get() = (this as? kotlinx.serialization.json.JsonPrimitive)?.booleanOrNull ?: false

    private fun escapeJson(value: String): String = buildString {
        value.forEach { c ->
            when (c) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(c)
            }
        }
    }

    /**
     * Checks whether a subject language tag or video title matches a preference value,
     * handling case differences and common aliases (e.g. "ptbr" <-> "Portuguese", "Bangla" <-> "Bengali").
     */
    private fun matchesLanguage(text: String, prefValue: String): Boolean {
        if (prefValue.isBlank()) return false
        return when {
            prefValue.contains("original", ignoreCase = true) ->
                text.contains("original", ignoreCase = true)

            prefValue.equals("ptbr", ignoreCase = true) || prefValue.contains("portuguese", ignoreCase = true) ->
                text.contains("portuguese", ignoreCase = true) ||
                    text.contains("português", ignoreCase = true) ||
                    text.contains("ptbr", ignoreCase = true) ||
                    text.contains("pt-br", ignoreCase = true)

            prefValue.equals("Bangla", ignoreCase = true) || prefValue.equals("Bengali", ignoreCase = true) ->
                text.contains("bangla", ignoreCase = true) || text.contains("bengali", ignoreCase = true)

            prefValue.equals("SpanishLatam", ignoreCase = true) ->
                text.contains("spanishlatam", ignoreCase = true) ||
                    text.contains("spanish (latam)", ignoreCase = true) ||
                    text.contains("latin spanish", ignoreCase = true) ||
                    text.contains("latam", ignoreCase = true)

            prefValue.equals("Indonesian", ignoreCase = true) ->
                text.contains("indonesian", ignoreCase = true) || text.contains("indonesia", ignoreCase = true)

            prefValue.equals("Tagalog", ignoreCase = true) ->
                text.contains("tagalog", ignoreCase = true) || text.contains("filipino", ignoreCase = true)

            else -> text.contains(prefValue, ignoreCase = true)
        }
    }

    override fun List<Video>.sortVideos(): List<Video> {
        val quality = preferences.getString(PREF_QUALITY_KEY, PREF_QUALITY_DEFAULT) ?: PREF_QUALITY_DEFAULT
        val audio = preferences.getString(PREF_AUDIO_KEY, PREF_AUDIO_DEFAULT) ?: PREF_AUDIO_DEFAULT
        return this.sortedWith(
            compareByDescending<Video> { matchesLanguage(it.videoTitle, audio) }
                .thenByDescending { it.videoTitle.contains("Original", ignoreCase = true) }
                .thenByDescending { it.videoTitle.contains("MP4", ignoreCase = true) }
                .thenByDescending { it.videoTitle.contains(quality, ignoreCase = true) }
                .thenByDescending { it.resolution ?: 0 },
        )
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        val dubSourcePref = ListPreference(screen.context).apply {
            key = PREF_DUB_SOURCE_KEY
            title = PREF_DUB_SOURCE_TITLE
            entries = PREF_DUB_SOURCE_ENTRIES
            entryValues = PREF_DUB_SOURCE_VALUES
            setDefaultValue(PREF_DUB_SOURCE_DEFAULT)
            summary = "Choose whether to use only the mobile API dub list or merge extra dubs from the H5 website API (limited). Currently: %s"
            isVisible = !isH5Mode()
        }

        ListPreference(screen.context).apply {
            key = PREF_API_MODE_KEY
            title = PREF_API_MODE_TITLE
            entries = PREF_API_MODE_ENTRIES
            entryValues = PREF_API_MODE_VALUES
            setDefaultValue(PREF_API_MODE_DEFAULT)
            summary = "Mobile API (recommended) or H5 website API (limited: fewer streams and stricter rate limits). Currently: %s"
            setOnPreferenceChangeListener { _, newValue ->
                dubSourcePref.isVisible = (newValue as? String) != "h5"
                true
            }
        }.also { screen.addPreference(it) }

        screen.addPreference(dubSourcePref)

        val savedHost = preferences.getString(PREF_HOST_KEY, PREF_HOST_DEFAULT)
        if (savedHost == null || savedHost !in PREF_HOST_VALUES) {
            preferences.edit().putString(PREF_HOST_KEY, PREF_HOST_DEFAULT).apply()
        }

        ListPreference(screen.context).apply {
            key = PREF_HOST_KEY
            title = PREF_HOST_TITLE
            entries = PREF_HOST_ENTRIES
            entryValues = PREF_HOST_VALUES
            setDefaultValue(PREF_HOST_DEFAULT)
            summary = "%s"
        }.also { screen.addPreference(it) }

        ListPreference(screen.context).apply {
            key = PREF_QUALITY_KEY
            title = PREF_QUALITY_TITLE
            entries = PREF_QUALITY_ENTRIES
            entryValues = PREF_QUALITY_VALUES
            setDefaultValue(PREF_QUALITY_DEFAULT)
            summary = "%s"
        }.also { screen.addPreference(it) }

        ListPreference(screen.context).apply {
            key = PREF_AUDIO_KEY
            title = PREF_AUDIO_TITLE
            entries = PREF_AUDIO_ENTRIES
            entryValues = PREF_AUDIO_VALUES
            setDefaultValue(PREF_AUDIO_DEFAULT)
            summary = "%s"
        }.also { screen.addPreference(it) }

        MultiSelectListPreference(screen.context).apply {
            key = PREF_AUDIO_EXCLUDE_KEY
            title = PREF_AUDIO_EXCLUDE_TITLE
            entries = PREF_AUDIO_ENTRIES
            entryValues = PREF_AUDIO_VALUES
            setDefaultValue(emptySet<String>())
        }.also { screen.addPreference(it) }

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_ENABLE_DASH_KEY
            title = PREF_ENABLE_DASH_TITLE
            summary = PREF_ENABLE_DASH_SUMMARY
            setDefaultValue(PREF_ENABLE_DASH_DEFAULT)
        }.also { screen.addPreference(it) }

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_THUMBNAILS_KEY
            title = PREF_THUMBNAILS_TITLE
            setDefaultValue(PREF_THUMBNAILS_DEFAULT)
        }.also { screen.addPreference(it) }
    }
    override fun getFilterList(): AnimeFilterList = AnimeFilterList(
        SortFilter(),
        TypeFilter(),
        LanguageFilter(),
        GenreFilter(),
        YearFilter(),
        CountryFilter(),
        AnimeFilter.Separator(),
        RankingFilter(),
    )

    private class SortFilter : AnimeFilter.Select<String>("Sort", arrayOf("Default", "ForYou", "Hottest", "Rating", "Latest")) {
        fun toId() = when (state) {
            1 -> "ForYou"
            2 -> "Hottest"
            3 -> "Rating"
            4 -> "Latest"
            else -> "ForYou"
        }
    }

    private class TypeFilter : AnimeFilter.Select<String>("Type", arrayOf("All", "Movie", "TV Series", "Animation")) {
        fun toId() = when (state) {
            1 -> "1"

            // Movie
            2 -> "2"

            // TV Series
            3 -> "ANIMATION"

            else -> "0"
        }
    }

    private class LanguageFilter :
        AnimeFilter.Select<String>(
            "Language/Dub",
            arrayOf(
                "All", "English Dub", "Hindi Dub", "Bangla dub", "French Dub", "Urdu Dub", "Tamil Dub", "Telugu Dub", "Punjabi Dub", "Malayalam Dub", "Kannada Dub", "Arabic Dub", "Arabic Sub", "Tagalog Dub", "Indonesian Dub", "Russian Dub", "Kurdish Sub", "Spanish Dub", "Spanish Sub", "SpanishLatam Dub",
            ),
        ) {
        fun toId() = if (state == 0) "All" else values[state]
    }

    private class GenreFilter :
        AnimeFilter.Select<String>(
            "Genre",
            arrayOf(
                "All", "Action", "Adventure", "Animation", "Anime", "Biography", "Bollywood", "Comedy", "Crime", "Documentary", "Drama", "Family", "Fantasy", "Film-Noir", "Game-Show", "History", "Horror", "Music", "Musical", "Mystery", "News", "Nollywood", "Reality-TV", "Romance", "Sci-Fi", "Sci-Fi & Fantasy", "Short", "Sport", "Talk-Show", "Thriller", "War", "Western", "Other",
            ),
        ) {
        fun toId() = if (state == 0) "All" else values[state]
    }

    private class YearFilter : AnimeFilter.Select<String>("Year", arrayOf("All") + (2026 downTo 2020).map { it.toString() }.toTypedArray() + arrayOf("2010s", "2000s", "1990s", "1980s", "Other")) {
        fun toId() = if (state == 0) "All" else values[state]
    }

    private class CountryFilter :
        AnimeFilter.Select<String>(
            "Country",
            arrayOf(
                "All", "United States", "United Kingdom", "Korea", "Japan", "Bangladesh", "China", "Egypt", "France", "Germany", "India", "Indonesia", "Iraq", "Italy", "Ivory Coast", "Kenya", "Lebanon", "Mexico", "Morocco", "Nigeria", "Pakistan", "Philippines", "Russia", "Saudi Arabia", "South Africa", "Spain", "Syria", "Thailand", "Malaysia", "Turkey", "Other",
            ),
        ) {
        fun toId() = if (state == 0) "All" else values[state]
    }

    private class RankingFilter :
        AnimeFilter.Select<String>(
            "Ranking List (Global)",
            arrayOf(
                "None",
                "Trending Now",
                "Cinema",
                "Bollywood",
                "Hollywood",
                "South Indian",
                "Hot Short TV",
                "Trending Bengali Movies",
                "Trending Bengali TV",
                "Asian",
                "Top Series This Week",
                "Anime",
                "Korean Drama",
                "Chinese Drama",
                "Indian Drama",
                "Reality-TV",
                "Western TV",
                "Turkish Drama",
            ),
        ) {
        fun toId() = when (state) {
            1 -> "8610422883619422240"
            2 -> "5692654647815587592"
            3 -> "414907768299210008"
            4 -> "8019599703232971616"
            5 -> "3859721901924910512"
            6 -> "5740267679764693592"
            7 -> "5837669637445565960"
            8 -> "735765054104261208"
            9 -> "5429170738815291968"
            10 -> "5606549574572819920"
            11 -> "8434602210994128512"
            12 -> "7878715743607948784"
            13 -> "8788126208987989488"
            14 -> "4903182713986896328"
            15 -> "1255898847918934600"
            16 -> "3910636007619709856"
            17 -> "5177200225164885656"
            else -> ""
        }
    }

    companion object {
        private const val CLIENT_VERSION_CODE = 50020142
        private const val PLAYBACK_VERSION_CODE = 50020132

        private const val PREF_HOST_KEY = "api_host"
        private const val PREF_HOST_TITLE = "API Host"

        // aoneroom hosts report cdnThrottleLevel=0 and serve streams from the
        // unthrottled sacdn (CloudFront) CDN (~6.7 MB/s aggregate); inmoviebox
        // hosts report cdnThrottleLevel=1 and route to the throttled sbcdn3
        // Edge-Cache CDN (~0.6 MB/s aggregate — constant buffering). Default
        // and ordering follow the working reference providers (api3 first).
        private const val PREF_API_MODE_KEY = "pref_api_mode"
        private const val PREF_API_MODE_TITLE = "API Mode"
        private const val PREF_API_MODE_DEFAULT = "mobile"
        private val PREF_API_MODE_ENTRIES = arrayOf(
            "Mobile API (Recommended)",
            "H5 Website API (Limited)",
        )
        private val PREF_API_MODE_VALUES = arrayOf(
            "mobile",
            "h5",
        )

        private const val PREF_DUB_SOURCE_KEY = "pref_dub_source"
        private const val PREF_DUB_SOURCE_TITLE = "Dub List Source"
        private const val PREF_DUB_SOURCE_DEFAULT = "h5"
        private val PREF_DUB_SOURCE_ENTRIES = arrayOf(
            "H5 Website API (Merge all dubs)",
            "Mobile API only",
        )
        private val PREF_DUB_SOURCE_VALUES = arrayOf(
            "h5",
            "mobile",
        )

        private const val PREF_HOST_DEFAULT = "https://api3.aoneroom.com"
        private val PREF_HOST_ENTRIES = arrayOf(
            "api3.aoneroom.com (Recommended)",
            "api4sg.aoneroom.com",
            "api6.aoneroom.com",
            "api4.aoneroom.com",
            "apig.inmoviebox.com (slow CDN)",
        )
        private val PREF_HOST_VALUES = arrayOf(
            "https://api3.aoneroom.com",
            "https://api4sg.aoneroom.com",
            "https://api6.aoneroom.com",
            "https://api4.aoneroom.com",
            "https://apig.inmoviebox.com",
        )

        private const val PREF_QUALITY_KEY = "preferred_quality"
        private const val PREF_QUALITY_TITLE = "Preferred Quality"
        private const val PREF_QUALITY_DEFAULT = "1080"
        private val PREF_QUALITY_ENTRIES = arrayOf("1080p", "720p", "480p", "360p")
        private val PREF_QUALITY_VALUES = arrayOf("1080", "720", "480", "360")

        private const val PREF_AUDIO_KEY = "preferred_audio"
        private const val PREF_AUDIO_TITLE = "Preferred Audio (Dub/Sub)"
        private const val PREF_AUDIO_DEFAULT = "English"
        private val PREF_AUDIO_ENTRIES = arrayOf(
            "English",
            "Original",
            "Original Audio",
            "Japanese",
            "Hindi",
            "Bangla",
            "Urdu",
            "Tamil",
            "Telugu",
            "Punjabi",
            "Malayalam",
            "Kannada",
            "Arabic",
            "French",
            "Spanish",
            "Spanish (Latam)",
            "Portuguese (Brazil)",
            "Indonesian",
            "Russian",
            "Tagalog",
            "Korean",
        )
        private val PREF_AUDIO_VALUES = arrayOf(
            "English",
            "Original",
            "Original Audio",
            "Japanese",
            "Hindi",
            "Bangla",
            "Urdu",
            "Tamil",
            "Telugu",
            "Punjabi",
            "Malayalam",
            "Kannada",
            "Arabic",
            "French",
            "Spanish",
            "SpanishLatam",
            "ptbr",
            "Indonesian",
            "Russian",
            "Tagalog",
            "Korean",
        )

        private const val PREF_AUDIO_EXCLUDE_KEY = "pref_audio_exclude"
        private const val PREF_AUDIO_EXCLUDE_TITLE = "Excluded Audio Languages"

        private const val PREF_ENABLE_DASH_KEY = "pref_enable_dash"
        private const val PREF_ENABLE_DASH_TITLE = "Enable DASH streams (Mobile API)"
        private const val PREF_ENABLE_DASH_SUMMARY = "Include mobile API DASH (.mpd) streams. TV BFF MP4 is always added and preferred."
        private const val PREF_ENABLE_DASH_DEFAULT = true

        private const val PREF_THUMBNAILS_KEY = "pref_show_thumbnails"
        private const val PREF_THUMBNAILS_TITLE = "Show episode thumbnails"
        private const val PREF_THUMBNAILS_DEFAULT = true

        private var bearerToken: String? = null

        fun decodeJwtExpiry(token: String): Long {
            return try {
                val payload = token.split(".").getOrNull(1) ?: return 0L
                val padded = payload.replace("-", "+").replace("_", "/")
                    .let { it + "=".repeat((4 - it.length % 4) % 4) }
                val jsonStr = String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
                val expRegex = """"exp"\s*:\s*(\d+)""".toRegex()
                expRegex.find(jsonStr)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            } catch (_: Exception) {
                0L
            }
        }

        fun isTokenValid(token: String?): Boolean {
            if (token.isNullOrBlank()) return false
            val exp = decodeJwtExpiry(token)
            return exp > System.currentTimeMillis() / 1000 + 3600
        }
    }
}
