package eu.kanade.tachiyomi.animeextension.en.shuttletv

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import keiyoushi.utils.applicationContext
import okhttp3.Headers
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Resolves the stream URL for a CineSrc embed by loading it in a WebView.
 *
 * The player's challenge/mint flow is VM-obfuscated and rotates often, so we
 * let the site run its own JavaScript and intercept the resulting HLS/MP4
 * request instead of reimplementing the crypto. The player auto-selects
 * servers from the `server-order` localStorage entry, which lets us force the
 * provider the user picked.
 */
class ShuttleWebViewExtractor(
    private val headers: Headers,
    private val providerIds: List<String>,
) {

    @SuppressLint("SetJavaScriptEnabled")
    fun extractStreamUrl(path: String, providerId: String): String? {
        val embedUrl = embedUrlFromPath(path) ?: return null

        val latch = CountDownLatch(1)
        var streamUrl: String? = null
        var webView: WebView? = null
        val cancelled = AtomicBoolean(false)
        val loadCount = AtomicInteger(0)
        val reloaded = AtomicBoolean(false)
        val order = buildProviderOrder(providerId)

        Handler(Looper.getMainLooper()).post {
            try {
                webView = WebView(applicationContext).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.databaseEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    (headers["User-Agent"] ?: DEFAULT_UA).let { settings.userAgentString = it }

                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                            loadCount.incrementAndGet()
                            super.onPageStarted(view, url, favicon)
                        }

                        override fun shouldInterceptRequest(
                            view: WebView?,
                            request: WebResourceRequest?,
                        ): WebResourceResponse? {
                            val url = request?.url?.toString() ?: return super.shouldInterceptRequest(view, request)
                            if (loadCount.get() >= 2 && !cancelled.get() && isStreamUrl(url)) {
                                if (streamUrl == null) {
                                    streamUrl = url
                                    latch.countDown()
                                }
                            }
                            return super.shouldInterceptRequest(view, request)
                        }

                        override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                            if (cancelled.get()) return
                            if (reloaded.compareAndSet(false, true)) {
                                val js = """
                                    (function() {
                                        try {
                                            localStorage.setItem("server-order", JSON.stringify($order));
                                        } catch (e) {}
                                        setTimeout(function() { try { location.reload(); } catch (e) {} }, 50);
                                    })();
                                """.trimIndent()
                                view?.evaluateJavascript(js, null)
                            } else {
                                val triggerJs = """
                                    (function() {
                                        var tries = 0;
                                        var iv = setInterval(function() {
                                            if (++tries > 40) { clearInterval(iv); return; }
                                            document.querySelectorAll('button').forEach(function(b) {
                                                var t = (b.innerText || '').trim();
                                                if (t === 'Continue Anyways' || t === 'Start over' || t === 'Resume') {
                                                    try { b.click(); } catch (e) {}
                                                }
                                            });
                                            var v = document.querySelector('video');
                                            if (v && v.paused) { try { v.play(); } catch (e) {} }
                                        }, 400);
                                    })();
                                """.trimIndent()
                                view?.evaluateJavascript(triggerJs, null)
                            }
                        }

                        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                            if (view == webView) {
                                webView?.destroy()
                                webView = null
                            }
                            latch.countDown()
                            return true
                        }
                    }
                    loadUrl(embedUrl)
                }
            } catch (_: Exception) {
                latch.countDown()
            }
        }

        try {
            latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            // ignore
        } finally {
            cancelled.set(true)
            Handler(Looper.getMainLooper()).post {
                runCatching {
                    webView?.stopLoading()
                    webView?.destroy()
                    webView = null
                }
            }
        }

        return streamUrl
    }

    private fun isStreamUrl(url: String): Boolean {
        val lower = url.lowercase()
        if (lower.contains("favicon") || lower.contains("thumbnails") || lower.contains("/subtitles/")) return false
        return lower.contains(".m3u8") || lower.contains(".mp4")
    }

    private fun buildProviderOrder(providerId: String): String {
        val ids = (listOf(providerId) + providerIds + listOf("febbox-hls", "febbox-mp4"))
            .filter { it.isNotBlank() }
            .distinct()
        return ids.joinToString(",", "[", "]") { "\"${it.replace("\"", "\\\"")}\"" }
    }

    private fun embedUrlFromPath(path: String): String? {
        val parts = path.trim('/').split('/')
        val id = parts.getOrNull(1)?.takeIf { it.isNotBlank() } ?: return null
        return if (parts.firstOrNull() == "movie") {
            "$CINESRC_ORIGIN/embed/movie/$id"
        } else {
            val season = parts.getOrNull(2) ?: "1"
            val episode = parts.getOrNull(3) ?: "1"
            "$CINESRC_ORIGIN/embed/tv/$id?s=$season&e=$episode"
        }
    }

    companion object {
        private const val CINESRC_ORIGIN = "https://cinesrc.st"
        private const val TIMEOUT_SECONDS = 75L
        private const val DEFAULT_UA =
            "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
    }
}
