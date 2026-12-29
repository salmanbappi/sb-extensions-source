package eu.kanade.tachiyomi.animeextension.en.animenexus

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Loads the actual `anime.nexus` watch page (where the inline Turnstile widget lives),
 * waits briefly for auto-pass, and otherwise crops and displays the widget in a dimmed
 * dialog on the foreground Activity (following Keiyoushi's `TurnstileHelper` pattern).
 */
internal object InlineTurnstileHelper {

    private const val AUTO_PASS_GRACE_MS = 3_500L
    private const val NO_WIDGET_TIMEOUT_MS = 20_000L
    private const val INTERACTIVE_TIMEOUT_MS = 180_000L
    private const val POLL_INTERVAL_MS = 300L

    private val mainHandler = Handler(Looper.getMainLooper())

    @SuppressLint("SetJavaScriptEnabled")
    fun solve(
        watchUrl: String,
        cookieJar: CookieJar,
        userAgent: String?,
    ): Boolean {
        val app = Injekt.get<Application>()
        val targetUrl = watchUrl.toHttpUrlOrNull() ?: return false
        val previousClearance = readClearance(watchUrl, targetUrl.host)

        val latch = CountDownLatch(1)
        val solved = AtomicBoolean(false)
        val showing = AtomicBoolean(false)
        val widgetFoundAt = arrayOf(0L)
        val startedAt = System.currentTimeMillis()

        var webView: WebView? = null
        var dialog: Dialog? = null
        var currentCrop: Rect? = null

        val metrics = app.resources.displayMetrics
        val pageWidth = metrics.widthPixels.coerceAtLeast(1)
        val pageHeight = metrics.heightPixels.coerceAtLeast(1)

        fun finish(success: Boolean) {
            if (success) solved.set(true)
            latch.countDown()
        }

        fun checkCookiesAndSync(): Boolean {
            val current = readClearance(watchUrl, targetUrl.host)
            if (current.isNullOrBlank() || current == previousClearance) return false
            syncCookies(watchUrl, targetUrl.host, cookieJar)
            return true
        }

        fun dismissDialog() {
            val d = dialog ?: return
            dialog = null
            runCatching {
                d.setOnDismissListener(null)
                d.setOnCancelListener(null)
                if (d.isShowing) d.dismiss()
            }
            webView?.let { wv ->
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.translationX = 0f
                wv.translationY = 0f
            }
        }

        fun placeWebViewInDialog(d: Dialog, wv: WebView, crop: Rect) {
            (wv.parent as? ViewGroup)?.removeView(wv)
            val cropW = crop.width().coerceIn(1, pageWidth)
            val cropH = crop.height().coerceIn(1, pageHeight)
            val box = FrameLayout(d.context).apply {
                clipChildren = true
                clipToPadding = true
                addView(wv, FrameLayout.LayoutParams(pageWidth, pageHeight))
                wv.translationX = -crop.left.toFloat()
                wv.translationY = -crop.top.toFloat()
            }
            val root = FrameLayout(d.context).apply {
                setOnClickListener { finish(false) }
                addView(box, FrameLayout.LayoutParams(cropW, cropH, Gravity.CENTER))
            }
            d.setContentView(root, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        fun showOverlay(crop: Rect) {
            val wv = webView ?: return
            val activity = findResumedActivity() ?: return
            if (activity.isFinishing || activity.isDestroyed) return

            currentCrop = crop
            val existing = dialog
            if (existing != null && existing.isShowing) {
                placeWebViewInDialog(existing, wv, crop)
                return
            }

            showing.set(true)
            val d = Dialog(activity).apply {
                setCancelable(true)
                setCanceledOnTouchOutside(true)
                setOnCancelListener { finish(false) }
                window?.apply {
                    setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                    setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
                    addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
                    setDimAmount(0.72f)
                }
            }
            dialog = d
            placeWebViewInDialog(d, wv, crop)
            runCatching { d.show() }.onFailure { finish(false) }
        }

        val pollRunnable = object : Runnable {
            override fun run() {
                if (latch.count == 0L) return

                if (checkCookiesAndSync()) {
                    finish(true)
                    return
                }

                val elapsed = System.currentTimeMillis() - startedAt
                val maxTime = if (showing.get()) INTERACTIVE_TIMEOUT_MS else NO_WIDGET_TIMEOUT_MS
                if (elapsed >= maxTime) {
                    finish(false)
                    return
                }

                webView?.evaluateJavascript(WIDGET_RECT_SCRIPT) { raw ->
                    if (latch.count == 0L) return@evaluateJavascript
                    val rect = parseRect(raw)
                    if (rect != null) {
                        val now = System.currentTimeMillis()
                        if (widgetFoundAt[0] == 0L) widgetFoundAt[0] = now
                        val shouldShow = now - widgetFoundAt[0] >= AUTO_PASS_GRACE_MS
                        if (shouldShow && (!showing.get() || rect != currentCrop)) {
                            showOverlay(rect)
                        }
                    }
                }

                mainHandler.postDelayed(this, POLL_INTERVAL_MS)
            }
        }

        mainHandler.post {
            val baseContext = findResumedActivity() ?: app
            val wv = WebView(themedContext(baseContext)).apply {
                settings.apply {
                    javaScriptEnabled = true
                    domStorageEnabled = true
                    useWideViewPort = true
                    loadWithOverviewMode = true
                    cacheMode = WebSettings.LOAD_DEFAULT
                    if (!userAgent.isNullOrBlank()) {
                        userAgentString = userAgent.replace("; wv", "")
                    }
                }
                val cm = CookieManager.getInstance()
                cm.setAcceptCookie(true)
                cm.setAcceptThirdPartyCookies(this, true)

                layoutParams = ViewGroup.LayoutParams(pageWidth, pageHeight)
                measure(
                    View.MeasureSpec.makeMeasureSpec(pageWidth, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(pageHeight, View.MeasureSpec.EXACTLY),
                )
                layout(0, 0, pageWidth, pageHeight)

                addJavascriptInterface(
                    object {
                        @Suppress("unused")
                        @JavascriptInterface
                        fun onCleared() {
                            mainHandler.post {
                                if (checkCookiesAndSync()) finish(true)
                            }
                        }
                    },
                    "AnimeNexusTurnstile",
                )

                webViewClient = object : WebViewClient() {
                    override fun onPageFinished(view: WebView?, url: String?) {
                        if (checkCookiesAndSync()) {
                            finish(true)
                        }
                    }

                    override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                        finish(false)
                        return true
                    }
                }
            }
            webView = wv
            wv.loadUrl(watchUrl)
            mainHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
        }

        try {
            latch.await(INTERACTIVE_TIMEOUT_MS + 5_000L, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        val destroyLatch = CountDownLatch(1)
        mainHandler.post {
            mainHandler.removeCallbacks(pollRunnable)
            dismissDialog()
            webView?.let { wv ->
                runCatching {
                    wv.removeJavascriptInterface("AnimeNexusTurnstile")
                    wv.stopLoading()
                    (wv.parent as? ViewGroup)?.removeView(wv)
                    wv.destroy()
                }
            }
            webView = null
            destroyLatch.countDown()
        }
        destroyLatch.await(2, TimeUnit.SECONDS)

        return solved.get()
    }

    private fun readClearance(watchUrl: String, host: String): String? {
        val cm = CookieManager.getInstance()
        val candidates = listOf(watchUrl, "https://$host/", "https://api.$host/")
        for (url in candidates) {
            val raw = cm.getCookie(url) ?: continue
            val value = raw.split(';')
                .map { it.trim() }
                .firstOrNull { it.startsWith("cf_clearance=") }
                ?.substringAfter('=')
                ?.takeIf { it.isNotBlank() }
            if (value != null) return value
        }
        return null
    }

    private fun syncCookies(watchUrl: String, host: String, cookieJar: CookieJar) {
        val cm = CookieManager.getInstance()
        cm.flush()
        val rawCookies = listOf(watchUrl, "https://$host/", "https://api.$host/")
            .mapNotNull { cm.getCookie(it) }
            .flatMap { it.split(';') }
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
        if (rawCookies.isEmpty()) return
        val urls = listOfNotNull(
            watchUrl.toHttpUrlOrNull(),
            "https://$host/".toHttpUrlOrNull(),
            "https://api.$host/".toHttpUrlOrNull(),
        )
        urls.forEach { target ->
            val parsed = rawCookies.mapNotNull { Cookie.parse(target, it) }
            if (parsed.isNotEmpty()) {
                runCatching { cookieJar.saveFromResponse(target, parsed) }
            }
        }
    }

    private fun parseRect(raw: String?): Rect? {
        if (raw.isNullOrBlank() || raw == "null") return null
        val cleaned = raw.trim().trim('"')
        val parts = cleaned.split(',').mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return null
        val rect = Rect(parts[0], parts[1], parts[2], parts[3])
        return rect.takeIf { it.width() > 20 && it.height() > 20 }
    }

    private fun themedContext(base: Context): Context {
        val nightMode = base.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val theme = if (nightMode == Configuration.UI_MODE_NIGHT_YES) {
            android.R.style.Theme_DeviceDefault
        } else {
            android.R.style.Theme_DeviceDefault_Light
        }
        return ContextThemeWrapper(base, theme)
    }

    @SuppressLint("PrivateApi", "DiscouragedPrivateApi")
    private fun findResumedActivity(): Activity? = runCatching {
        val threadClass = Class.forName("android.app.ActivityThread")
        val thread = threadClass.getMethod("currentActivityThread").invoke(null)
        val activities = threadClass.getDeclaredField("mActivities")
            .apply { isAccessible = true }
            .get(thread) as Map<*, *>
        activities.values.firstNotNullOfOrNull { record ->
            val cls = record!!.javaClass
            val paused = cls.getDeclaredField("paused").apply { isAccessible = true }.getBoolean(record)
            if (paused) null else cls.getDeclaredField("activity").apply { isAccessible = true }.get(record) as? Activity
        }
    }.getOrNull()?.takeIf { !it.isFinishing && !it.isDestroyed }

    private val WIDGET_RECT_SCRIPT = """
        (function() {
            if (document.cookie && document.cookie.indexOf('cf_clearance=') !== -1) {
                try { AnimeNexusTurnstile.onCleared(); } catch (e) {}
            }
            var el = document.querySelector('input[name="cf-turnstile-response"]')?.parentElement
                || document.querySelector('iframe[src*="challenges.cloudflare.com"]');
            if (!el) return null;
            el.scrollIntoView({ block: 'center', inline: 'center' });
            var r = el.getBoundingClientRect();
            if (r.width < 20 || r.height < 20) return null;
            var dpr = window.devicePixelRatio || 1;
            var w = Math.min(r.width, 320);
            var h = Math.min(r.height, 120);
            var left = Math.round(r.left * dpr);
            var top = Math.round(r.top * dpr);
            var right = Math.round((r.left + w) * dpr);
            var bottom = Math.round((r.top + h) * dpr);
            return left + ',' + top + ',' + right + ',' + bottom;
        })();
    """.trimIndent()
}
