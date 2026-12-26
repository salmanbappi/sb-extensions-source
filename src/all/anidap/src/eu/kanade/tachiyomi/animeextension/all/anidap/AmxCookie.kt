package eu.kanade.tachiyomi.animeextension.all.anidap

import android.annotation.SuppressLint
import android.app.Application
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Fetches the `_amx_id` cookie that chad.anidap.lol issues after its browser check.
 *
 * The API answers with opaque `v1.` source tokens unless the request presents this cookie. A
 * WebView is used because the cookie is created by the site's JavaScript challenge and is bound
 * to the WebView's user agent.
 */
internal object AmxCookie {
    private const val HOST = "https://chad.anidap.lol"
    private const val TRIGGER_URL = "$HOST/rest/api/servers?id=one-piece-p8k27&epNum=1"
    private const val COOKIE_NAME = "_amx_id"
    private const val TIMEOUT_MS = 30_000L
    private const val RETRY_DELAY_MS = 5 * 60 * 1000L
    private const val COOKIE_TTL_MS = 45 * 60 * 1000L

    private val mutex = Mutex()

    @Volatile private var cookie: String? = null

    @Volatile private var userAgent: String? = null

    @Volatile private var fetchedAt: Long = 0L

    @Volatile private var lastAttemptAt: Long = 0L

    fun cached(): Pair<String, String>? {
        val currentCookie = cookie ?: return null
        val currentUserAgent = userAgent ?: return null
        if (System.currentTimeMillis() - fetchedAt > COOKIE_TTL_MS) return null
        return currentCookie to currentUserAgent
    }

    fun seed(cookie: String, userAgent: String, fetchedAt: Long) {
        this.cookie = cookie
        this.userAgent = userAgent
        this.fetchedAt = fetchedAt
    }

    fun invalidate() {
        cookie = null
        userAgent = null
        fetchedAt = 0L
    }

    suspend fun get(application: Application): Pair<String, String>? = mutex.withLock {
        cached()?.let { return@withLock it }

        val now = System.currentTimeMillis()
        if (now - lastAttemptAt < RETRY_DELAY_MS) return@withLock null
        lastAttemptAt = now

        fetch(application)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun fetch(application: Application): Pair<String, String>? {
        val result = withTimeoutOrNull(TIMEOUT_MS) {
            suspendCancellableCoroutine<Pair<String, String>?> { continuation ->
                val handler = Handler(Looper.getMainLooper())
                var webView: WebView? = null
                var done = false
                var userAgent = ""
                lateinit var poll: Runnable

                fun finish(value: Pair<String, String>?) {
                    if (done) return
                    done = true
                    handler.removeCallbacks(poll)
                    handler.post { runCatching { webView?.destroy() } }
                    if (continuation.isActive) continuation.resume(value)
                }

                poll = Runnable {
                    if (!done) {
                        val cookies = runCatching {
                            CookieManager.getInstance().getCookie(HOST)
                        }.getOrNull()
                        if (!cookies.isNullOrBlank() && cookies.contains("$COOKIE_NAME=")) {
                            finish(cookies to userAgent)
                        } else {
                            handler.postDelayed(poll, 500L)
                        }
                    }
                }

                handler.post {
                    try {
                        val view = WebView(application)
                        webView = view
                        view.settings.javaScriptEnabled = true
                        view.settings.domStorageEnabled = true
                        userAgent = view.settings.userAgentString ?: ""
                        view.webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView?, url: String?) {
                                poll.run()
                            }
                        }
                        runCatching {
                            CookieManager.getInstance().setCookie(HOST, "$COOKIE_NAME=; Max-Age=0; path=/")
                            CookieManager.getInstance().flush()
                        }
                        view.loadUrl(TRIGGER_URL)
                        handler.postDelayed(poll, 500L)
                    } catch (_: Exception) {
                        finish(null)
                    }
                }

                continuation.invokeOnCancellation {
                    handler.post { finish(null) }
                }
            }
        }

        if (result != null) {
            cookie = result.first
            userAgent = result.second
            fetchedAt = System.currentTimeMillis()
        }
        return result
    }
}
