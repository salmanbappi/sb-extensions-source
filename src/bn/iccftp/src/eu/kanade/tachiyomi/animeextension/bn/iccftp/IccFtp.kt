package eu.kanade.tachiyomi.animeextension.bn.iccftp

import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.animesource.ConfigurableAnimeSource
import eu.kanade.tachiyomi.animesource.model.AnimeFilter
import eu.kanade.tachiyomi.animesource.model.AnimeFilterList
import eu.kanade.tachiyomi.animesource.model.AnimesPage
import eu.kanade.tachiyomi.animesource.model.Hoster
import eu.kanade.tachiyomi.animesource.model.SAnime
import eu.kanade.tachiyomi.animesource.model.SEpisode
import eu.kanade.tachiyomi.animesource.model.Video
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.POST
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.source.AniSource
import keiyoushi.source.CustomUrlPreferences
import keiyoushi.source.model.SAnimeUpdate
import keiyoushi.utils.delegate
import keiyoushi.utils.get
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.parseAs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Cookie
import okhttp3.FormBody
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.jsoup.nodes.Document
import uy.kohesive.injekt.injectLazy
import java.io.IOException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

@Source
abstract class IccFtp :
    AniSource(),
    ConfigurableAnimeSource {

    override val supportsLatest = true

    private val preferences by getPreferencesLazy()
    private val json: Json by injectLazy()
    private var sessionId: String by preferences.delegate("session_id", "")

    init {
        // The old settings screen saved the mirror under pref_domain. Carry it over before the generated
        // preference is created, because that resets overrideBaseUrl when no default is stored yet.
        CustomUrlPreferences.migrate(preferences, LEGACY_DOMAIN_KEY, DEFAULT_BASE_URL)
    }

    private val unsafeTrustManager = object : X509TrustManager {
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
        override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
    }

    private val unsafeSslSocketFactory = SSLContext.getInstance("TLS").apply {
        init(null, arrayOf<TrustManager>(unsafeTrustManager), SecureRandom())
    }.socketFactory

    private val unsafeBaseClient: OkHttpClient = network.client.newBuilder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .sslSocketFactory(unsafeSslSocketFactory, unsafeTrustManager)
        .hostnameVerifier { _, _ -> true }
        .build()

    private val cm by lazy { CookieManager(unsafeBaseClient) }

    private val sessionInterceptor = Interceptor { chain ->
        val originalRequest = chain.request()
        val originalUrl = originalRequest.url
        val urlString = originalUrl.toString()

        val request = originalRequest.newBuilder()
            .apply {
                val cookie = cm.getCookiesHeaders(urlString)
                if (cookie.isNotBlank()) {
                    removeHeader("Cookie")
                    addHeader("Cookie", cookie)
                }
            }
            .build()

        if (originalUrl.encodedPath == "/" && originalUrl.querySize == 0) {
            return@Interceptor chain.proceed(request)
        }

        val newUrl = if (originalUrl.queryParameter("session") == null && !originalUrl.encodedPath.contains("command.php")) {
            if (sessionId.isBlank()) fetchSessionId()
            request.url.newBuilder().addQueryParameter("session", sessionId).build()
        } else {
            request.url
        }

        val finalRequest = request.newBuilder().url(newUrl).build()
        val response = chain.proceed(finalRequest)

        if (response.request.url.encodedPath.contains("vfw.php") || (response.code == 302 && response.header("Location")?.contains("vfw.php") == true)) {
            response.close()
            sessionId = ""
            fetchSessionId()
            val retryUrl = originalUrl.newBuilder().setQueryParameter("session", sessionId).build()
            return@Interceptor chain.proceed(request.newBuilder().url(retryUrl).build())
        }

        response
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = this
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .sslSocketFactory(unsafeSslSocketFactory, unsafeTrustManager)
        .hostnameVerifier { _, _ -> true }
        .addInterceptor(sessionInterceptor)
        .followRedirects(true)
        .followSslRedirects(true)

    @Synchronized
    private fun fetchSessionId() {
        if (sessionId.isNotBlank()) return
        try {
            val response = unsafeBaseClient.newCall(GET(baseUrl, headers)).execute()
            val finalUrl = response.request.url
            response.close()
            val session = finalUrl.queryParameter("session")
            if (session != null) sessionId = session
        } catch (e: Exception) {}
    }

    private class CookieManager(private val client: OkHttpClient) {
        private var cookies = mutableMapOf<String, List<Cookie>>()
        private val lock = Any()

        fun getCookiesHeaders(url: String): String {
            val host = try {
                url.toHttpUrl().host
            } catch (e: Exception) {
                return ""
            }
            val currentCookies = synchronized(lock) {
                cookies[host] ?: fetchCookies(url).also { cookies[host] = it }
            }
            return currentCookies.joinToString("; ") { "${it.name}=${it.value}" }
        }

        private fun fetchCookies(url: String): List<Cookie> {
            val hostUrl = try {
                val u = url.toHttpUrl()
                "${u.scheme}://${u.host}/".toHttpUrl()
            } catch (e: Exception) {
                return emptyList()
            }

            val req = Request.Builder()
                .url(hostUrl)
                .build()
            return try {
                val res = client.newBuilder().followRedirects(false).build().newCall(req).execute()
                val cookieList = Cookie.parseAll(hostUrl, res.headers)
                res.close()
                cookieList
            } catch (e: IOException) {
                emptyList()
            }
        }
    }

    // Popular = Top Slider items (Page 1 only)
    override suspend fun getPopularAnime(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        if (page > 1) return@withContext AnimesPage(emptyList(), false)
        val doc = client.newCall(GET("$baseUrl/dashboard.php?category=0", headers)).execute().use { it.asJsoup() }
        val items = doc.select("div#post-slider-multipost div.item")
        val animeList = items.mapNotNull { item ->
            val link = item.parent() ?: return@mapNotNull null
            val url = link.attr("href")
            val imgStyle = item.selectFirst("div.img")?.attr("style") ?: ""
            val imgSrc = imgStyle.substringAfter("url('").substringBefore("')")
            val title = item.selectFirst("div.title span")?.text()

            if (url.isNotEmpty() && !title.isNullOrEmpty()) {
                SAnime.create().apply {
                    this.url = if (url.contains("session=")) {
                        url
                    } else if (url.contains("?")) {
                        "$url&session=$sessionId"
                    } else {
                        "$url?session=$sessionId"
                    }
                    this.title = title
                    this.thumbnail_url = if (imgSrc.isNotEmpty()) "$baseUrl/$imgSrc" else null
                }
            } else {
                null
            }
        }
        AnimesPage(animeList, false)
    }

    // Latest = Grid items with working infinite scroll
    override suspend fun getLatestUpdates(page: Int): AnimesPage = withContext(Dispatchers.IO) {
        val request = if (page == 1) {
            GET("$baseUrl/dashboard.php?category=0", headers)
        } else {
            val body = FormBody.Builder()
                .add("cpage", page.toString())
                .add("category", "0")
                .build()
            POST("$baseUrl/command.php", body = body)
        }
        val doc = client.newCall(request).execute().use { it.asJsoup() }
        parseAnimeList(doc, true)
    }

    override suspend fun getSearchAnime(page: Int, query: String, filters: AnimeFilterList): AnimesPage = withContext(Dispatchers.IO) {
        if (query.isNotBlank()) {
            if (page > 1) return@withContext AnimesPage(emptyList(), false)
            val mediaType = "application/x-www-form-urlencoded".toMediaType()
            val body = "cSearch=$query".toRequestBody(mediaType)
            val searchJson = client.newCall(POST("$baseUrl/command.php", body = body)).execute().use { response ->
                try {
                    response.parseAs<List<SearchJsonItem>>(json)
                } catch (_: Exception) {
                    emptyList()
                }
            }
            val animeList = searchJson.map { item ->
                SAnime.create().apply {
                    this.url = "player.php?play=${item.id}&session=$sessionId"
                    this.title = item.name ?: ""
                    this.thumbnail_url = "$baseUrl/files/${item.image}"
                }
            }
            return@withContext AnimesPage(animeList, false)
        }

        var category = "0"
        filters.forEach { filter ->
            when (filter) {
                is CategoryFilter -> if (filter.toValue() != "0") category = filter.toValue()
                is TVShowFilter -> if (filter.toValue() != "0") category = filter.toValue()
                is OtherFilter -> if (filter.toValue() != "0") category = filter.toValue()
                else -> {}
            }
        }

        // Use dashboard.php for categories
        val request = if (page == 1) {
            GET("$baseUrl/dashboard.php?category=$category", headers)
        } else {
            val body = FormBody.Builder()
                .add("cpage", page.toString())
                .add("category", category)
                .build()
            POST("$baseUrl/command.php", body = body)
        }
        val doc = client.newCall(request).execute().use { it.asJsoup() }
        parseAnimeList(doc, true)
    }

    private fun parseAnimeList(document: Document, hasNext: Boolean): AnimesPage {
        val items = document.select("div.post, div.post-item, div.post-wrapper > a, div.item > a")
        val animeList = mutableListOf<SAnime>()
        val seenUrls = mutableSetOf<String>()

        items.forEach { item ->
            val url = if (item.tagName() == "a") item.attr("href") else item.selectFirst("a")?.attr("href") ?: ""
            if (url.isBlank()) return@forEach

            val normalizedUrl = url.substringBefore("&session=").substringBefore("?session=")
            if (seenUrls.contains(normalizedUrl)) return@forEach

            // Skip slider items if present in the document
            if (item.parents().any { it.id() == "post-slider-multipost" }) return@forEach

            val img = item.selectFirst("img") ?: item.selectFirst("div.img")
            val title = img?.attr("alt") ?: item.selectFirst("div.title")?.text() ?: item.attr("title") ?: item.selectFirst("span")?.text()

            if (!title.isNullOrEmpty()) {
                animeList.add(
                    SAnime.create().apply {
                        this.url = if (url.contains("session=")) {
                            url
                        } else if (url.contains("?")) {
                            "$url&session=$sessionId"
                        } else {
                            "$url?session=$sessionId"
                        }
                        this.title = title
                        val imgSrc = img?.attr("src") ?: img?.attr("style")?.substringAfter("url('")?.substringBefore("')")
                        this.thumbnail_url = if (imgSrc != null) {
                            if (imgSrc.startsWith("http")) imgSrc else "$baseUrl/$imgSrc"
                        } else {
                            null
                        }
                    },
                )
                seenUrls.add(normalizedUrl)
            }
        }
        return AnimesPage(animeList, hasNext && animeList.isNotEmpty())
    }

    override suspend fun fetchAnimeUpdate(
        anime: SAnime,
        episodes: List<SEpisode>,
        fetchDetails: Boolean,
        fetchEpisodes: Boolean,
    ): SAnimeUpdate {
        if (!fetchDetails && !fetchEpisodes) {
            return SAnimeUpdate(anime, episodes)
        }

        val url = if (anime.url.contains("session=")) {
            anime.url
        } else if (anime.url.contains("?")) {
            "${anime.url}&session=$sessionId"
        } else {
            "${anime.url}?session=$sessionId"
        }
        val doc = withContext(Dispatchers.IO) {
            client.newCall(GET("$baseUrl/$url", headers)).execute().use { it.asJsoup() }
        }

        val updatedAnime = if (fetchDetails) {
            val table = doc.select(".table > tbody:nth-child(1)")
            SAnime.create().apply {
                this.url = anime.url
                title = anime.title
                thumbnail_url = anime.thumbnail_url
                description = table.select("tr:contains(Plot) td:last-child").text()
                genre = table.select("tr:contains(Genre) td:last-child").text()
                author = table.select("tr:nth-child(1)").text()
            }
        } else {
            anime
        }

        val updatedEpisodes = if (fetchEpisodes) {
            val downloadEpisode = doc.select(".btn-group > ul > li")
            if (downloadEpisode.isEmpty()) {
                val videoLink = doc.selectFirst("video source")?.attr("src")
                    ?: doc.selectFirst("a.btn:contains(DOWNLOAD)")?.attr("href")
                    ?: doc.selectFirst("a.btn")?.attr("href") ?: ""

                listOf(
                    SEpisode.create().apply {
                        name = "Play Movie"
                        this.url = videoLink
                        episode_number = 1F
                    },
                )
            } else {
                downloadEpisode.mapIndexed { index, it ->
                    val link = it.select("a").attr("href")
                    val nameText = it.select("a").text()
                    val span = it.select("span").text()
                    SEpisode.create().apply {
                        this.name = nameText.replace(span, "").trim()
                        this.url = link
                        this.episode_number = (index + 1).toFloat()
                    }
                }.reversed()
            }
        } else {
            episodes
        }

        return SAnimeUpdate(updatedAnime, updatedEpisodes)
    }

    override suspend fun fetchHosterList(episode: SEpisode): List<Hoster> {
        if (episode.url.isBlank()) throw IOException("Video URL is empty")
        val videoUrl = if (episode.url.startsWith("http")) episode.url else "$baseUrl/${episode.url}"
        return listOf(Hoster(hosterName = "Direct", hosterUrl = videoUrl))
    }

    override suspend fun fetchVideoList(hoster: Hoster): List<Video> = listOf(
        Video(videoUrl = hoster.hosterUrl, videoTitle = "Direct"),
    )

    override fun getFilterList() = AnimeFilterList(
        AnimeFilter.Header("Use only one filter at a time"),
        CategoryFilter(),
        TVShowFilter(),
        OtherFilter(),
    )

    private open class SelectFilter(name: String, val items: Array<Pair<String, String>>) : AnimeFilter.Select<String>(name, items.map { it.first }.toTypedArray()) {
        fun toValue() = items[state].second
    }

    private class CategoryFilter :
        SelectFilter(
            "Movies",
            arrayOf(
                "None" to "0", "3D" to "9", "4K" to "74", "Animated" to "33", "Anime" to "83", "Bangla (BD)" to "59",
                "Bangla (Kolkata)" to "60", "Chinese" to "76", "Documentaries" to "41", "Dual Audio" to "43",
                "English" to "19", "Exclusive Full-HD" to "44", "Hindi" to "2", "Indonesian" to "79",
                "Japanese" to "80", "Korean" to "75", "Other Foreign" to "64", "Pakistani" to "77",
                "Punjabi" to "71", "South Indian (Hindi Dub)" to "32", "South Indian" to "73",
            ),
        )

    private class TVShowFilter :
        SelectFilter(
            "TV Shows",
            arrayOf(
                "None" to "0", "Awards" to "38", "Bangla Drama" to "34", "Bangla Telefilm" to "35",
                "Serials (Animation)" to "82", "Serials (Anime)" to "78", "Serials (Bangla)" to "39",
                "Serials (Documentaries)" to "81", "Serials (Dual Audio)" to "72", "Serials (English)" to "36",
                "Serials (Hindi)" to "37", "Serials (Others)" to "70", "WWE" to "52",
            ),
        )

    private class OtherFilter :
        SelectFilter(
            "Others",
            arrayOf(
                "None" to "0", "E-Books" to "68", "Kids (Cartoon)" to "66", "Learning" to "53",
            ),
        )

    @Serializable data class SearchJsonItem(val id: String? = null, val image: String? = null, val name: String? = null)

    override fun setupPreferenceScreen(screen: PreferenceScreen) {}

    private companion object {
        /** Same default as `custom(...)` in build.gradle.kts. */
        const val DEFAULT_BASE_URL = "http://10.16.100.244"

        /** Key the extension saved the mirror under before it declared a custom base URL. */
        const val LEGACY_DOMAIN_KEY = "pref_domain"
    }
}
