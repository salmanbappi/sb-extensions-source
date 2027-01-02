package eu.kanade.tachiyomi.animeextension.all.animeonsen

import eu.kanade.tachiyomi.animeextension.all.animeonsen.AnimeOnsen.Companion.AO_USER_AGENT
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.util.asJsoup
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response

class SearchInterceptor(
    private val client: OkHttpClient,
    private val baseUrl: String,
    searchUrl: String,
) : Interceptor {

    @Volatile
    private var token: String? = null

    private val host: String = searchUrl.toHttpUrlOrNull()?.host ?: searchUrl

    private fun fetchToken(): String? = runCatching {
        val headers = Headers.headersOf("User-Agent", AO_USER_AGENT)
        client.newCall(GET(baseUrl, headers)).execute().use { response ->
            if (!response.isSuccessful) {
                null
            } else {
                response.asJsoup()
                    .selectFirst("meta[name=ao-search-token]")
                    ?.attr("content")
                    ?.trim()
                    ?.takeIf { it.isNotBlank() }
            }
        }
    }.getOrNull()

    @Synchronized
    private fun getOrRefreshToken(oldToken: String?): String? {
        if (token == oldToken) {
            token = fetchToken()
        }
        return token
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()

        if (originalRequest.url.host != host) {
            return chain.proceed(originalRequest)
        }

        val currentToken = getOrRefreshToken(null)
        val request = if (currentToken != null) {
            originalRequest.newBuilder()
                .header("Authorization", "Bearer $currentToken")
                .build()
        } else {
            originalRequest
        }

        val response = chain.proceed(request)

        if (response.code == 401 || response.code == 403) {
            val newToken = getOrRefreshToken(currentToken)
            if (newToken != null) {
                response.close()
                val newRequest = originalRequest.newBuilder()
                    .header("Authorization", "Bearer $newToken")
                    .build()
                return chain.proceed(newRequest)
            }
        }

        return response
    }
}
