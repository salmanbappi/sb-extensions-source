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
import android.util.Log
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayInputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Loads the actual `anime.nexus` watch page (where the inline Turnstile widget lives),
 * waits briefly for auto-pass, and otherwise crops and displays the widget in a dimmed
 * dialog on the foreground Activity (following Keiyoushi's `TurnstileHelper` pattern).
 *
 * Also captures the Turnstile token and `current_fingerprint` from `sessionStorage` so
 * [AnimeNexusStreamInterceptor] can authenticate with `prd-socket.anime.nexus/video`.
 */
internal object InlineTurnstileHelper {

    data class VerificationResult(
        val cleared: Boolean,
        val turnstileToken: String? = null,
        val fingerprint: String? = null,
        val attestationJson: String? = null,
        val webViewUserAgent: String? = null,
    )

    private const val TAG = "AnimeNexusTurnstile"
    private val SOCKET_COOKIE_NAMES = setOf("cf_clearance", "anime_nexus_session", "application_viewable", "sid", "nx-anonymous-viewer")
    private const val AUTO_PASS_GRACE_MS = 3_500L
    private const val NO_WIDGET_TIMEOUT_MS = 25_000L
    private const val INTERACTIVE_TIMEOUT_MS = 180_000L
    private const val POLL_INTERVAL_MS = 300L

    private val mainHandler = Handler(Looper.getMainLooper())

    @SuppressLint("SetJavaScriptEnabled")
    fun solve(
        watchUrl: String,
        cookieJar: CookieJar,
        userAgent: String?,
        requireTurnstileToken: Boolean = false,
    ): VerificationResult {
        val app = Injekt.get<Application>()
        val targetUrl = watchUrl.toHttpUrlOrNull() ?: return VerificationResult(false)
        val previousClearance = readClearance(watchUrl, targetUrl.host)

        val latch = CountDownLatch(1)
        val solved = AtomicBoolean(false)
        val showing = AtomicBoolean(false)
        val capturedToken = AtomicReference<String?>(null)
        val capturedFingerprint = AtomicReference<String?>(null)
        val capturedAttestation = AtomicReference<String?>(null)
        val capturedUserAgent = AtomicReference<String?>(null)
        val mainFrameChallenge = AtomicBoolean(false)
        var cfReloadCount = 0
        val widgetFoundAt = arrayOf(0L)
        val startedAt = System.currentTimeMillis()

        var webView: WebView? = null
        var dialog: Dialog? = null
        var currentCrop: Rect? = null

        val metrics = app.resources.displayMetrics
        val pageWidth = metrics.widthPixels.coerceAtLeast(1)
        val pageHeight = metrics.heightPixels.coerceAtLeast(1)

        fun finish(success: Boolean) {
            Log.d(TAG, "finish(success=$success, hasToken=${!capturedToken.get().isNullOrBlank()}, showing=${showing.get()})")
            if (success) {
                syncCookies(watchUrl, targetUrl.host, cookieJar)
                solved.set(true)
            }
            latch.countDown()
        }

        fun hasClearanceUpdate(): Boolean {
            val current = readClearance(watchUrl, targetUrl.host)
            if (current.isNullOrBlank()) return false
            return current != previousClearance || !capturedToken.get().isNullOrBlank()
        }

        fun checkCompletion(): Boolean {
            val hasAttestation = !capturedAttestation.get().isNullOrBlank()
            val hasToken = !capturedToken.get().isNullOrBlank()
            val hasClearance = hasClearanceUpdate()
            val ready = if (requireTurnstileToken) hasAttestation else (hasAttestation || hasClearance || hasToken)
            if (ready) {
                syncCookies(watchUrl, targetUrl.host, cookieJar)
                return true
            }
            return false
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
            val activity = findResumedActivity() ?: run {
                Log.w(TAG, "showOverlay: no resumed activity")
                return
            }
            if (activity.isFinishing || activity.isDestroyed) {
                Log.w(TAG, "showOverlay: activity finishing/destroyed")
                return
            }

            currentCrop = crop
            val existing = dialog
            if (existing != null && existing.isShowing) {
                placeWebViewInDialog(existing, wv, crop)
                return
            }

            showing.set(true)
            Log.d(TAG, "showOverlay: showing dialog on ${activity.javaClass.simpleName} crop=$crop")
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
            runCatching { d.show() }.onFailure {
                Log.e(TAG, "showOverlay failed", it)
                finish(false)
            }
        }

        val pollRunnable = object : Runnable {
            override fun run() {
                if (latch.count == 0L) return

                if (checkCompletion()) {
                    finish(true)
                    return
                }

                val elapsed = System.currentTimeMillis() - startedAt
                val maxTime = if (showing.get()) INTERACTIVE_TIMEOUT_MS else NO_WIDGET_TIMEOUT_MS
                if (elapsed >= maxTime) {
                    finish(false)
                    return
                }

                if (mainFrameChallenge.get()) {
                    val elapsed = System.currentTimeMillis() - startedAt
                    if (!showing.get() && elapsed >= AUTO_PASS_GRACE_MS) {
                        val boxW = (pageWidth * 0.9f).toInt().coerceAtMost((420 * metrics.density).toInt())
                        val boxH = (320 * metrics.density).toInt().coerceAtMost((pageHeight * 0.8f).toInt())
                        Log.d(TAG, "mainFrameChallenge visible fallback rect=(0,0,$boxW,$boxH)")
                        showOverlay(Rect(0, 0, boxW, boxH))
                    }
                    mainHandler.postDelayed(this, POLL_INTERVAL_MS)
                    return
                }

                webView?.evaluateJavascript(WIDGET_RECT_SCRIPT) { raw ->
                    if (latch.count == 0L) return@evaluateJavascript
                    val rect = parseRect(raw)
                    if (rect != null) {
                        val now = System.currentTimeMillis()
                        if (widgetFoundAt[0] == 0L) {
                            widgetFoundAt[0] = now
                            Log.d(TAG, "widget found rect=$rect")
                        }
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
                }
                capturedUserAgent.set(settings.userAgentString)
                Log.d(TAG, "WebView UA=${settings.userAgentString} | extUA=$userAgent")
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
                        fun onAttestation(responseJson: String, fingerprint: String?) {
                            Log.d(TAG, "onAttestation(len=${responseJson.length}, fpLen=${fingerprint?.length ?: 0}): ${responseJson.take(200)}")
                            if (responseJson.isNotBlank() && (responseJson.contains("refId") || responseJson.contains("\"ref\""))) {
                                capturedAttestation.set(responseJson)
                                if (!fingerprint.isNullOrBlank()) {
                                    capturedFingerprint.set(fingerprint)
                                }
                                mainHandler.post {
                                    if (checkCompletion()) finish(true)
                                }
                            }
                        }

                        @Suppress("unused")
                        @JavascriptInterface
                        fun onToken(token: String, fingerprint: String?) {
                            Log.d(TAG, "onToken(len=${token.length}, fpLen=${fingerprint?.length ?: 0})")
                            if (token.isNotBlank()) {
                                capturedToken.set(token)
                            }
                            if (!fingerprint.isNullOrBlank()) {
                                capturedFingerprint.set(fingerprint)
                            }
                            mainHandler.post {
                                if (checkCompletion()) finish(true)
                            }
                        }

                        @Suppress("unused")
                        @JavascriptInterface
                        fun onFingerprint(fingerprint: String) {
                            if (fingerprint.isNotBlank()) {
                                capturedFingerprint.set(fingerprint)
                            }
                        }
                    },
                    "AnimeNexusTurnstile",
                )

                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?,
                    ): WebResourceResponse? {
                        val host = request?.url?.host?.lowercase().orEmpty()
                        if (!mainFrameChallenge.get() && host.isNotEmpty() && !isAllowedHost(host)) {
                            return WebResourceResponse("text/plain", "utf-8", 204, "No Content", emptyMap(), ByteArrayInputStream(ByteArray(0)))
                        }
                        return null
                    }

                    override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                        if (!mainFrameChallenge.get()) {
                            view?.evaluateJavascript(HOOK_SCRIPT, null)
                        }
                    }

                    override fun onPageFinished(view: WebView?, url: String?) {
                        val title = view?.title.orEmpty()
                        val isCfPage = title.contains("Just a moment", ignoreCase = true)
                        mainFrameChallenge.set(isCfPage)
                        Log.d(TAG, "onPageFinished url=$url title=$title cf=$isCfPage")
                        if (isCfPage) {
                            cfReloadCount++
                            if (cfReloadCount == 3) {
                                Log.w(TAG, "Clearing stale cookies after 3 Cloudflare challenge reloads")
                                CookieManager.getInstance().removeAllCookies(null)
                                CookieManager.getInstance().flush()
                            }
                        } else {
                            cfReloadCount = 0
                            view?.evaluateJavascript(HOOK_SCRIPT, null)
                        }
                        if (checkCompletion()) {
                            finish(true)
                        }
                    }

                    override fun onReceivedHttpError(
                        view: WebView?,
                        request: WebResourceRequest?,
                        errorResponse: WebResourceResponse?,
                    ) {
                        if (request?.isForMainFrame == true) {
                            val code = errorResponse?.statusCode ?: 0
                            if (code == 403 || code == 503) {
                                mainFrameChallenge.set(true)
                            }
                            Log.w(TAG, "main frame HTTP $code url=${request.url}")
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

        return VerificationResult(
            cleared = solved.get(),
            turnstileToken = capturedToken.get(),
            fingerprint = capturedFingerprint.get(),
            attestationJson = capturedAttestation.get(),
            webViewUserAgent = capturedUserAgent.get(),
        )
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
        // Deduplicate by cookie name so rotated/overlapping cookies never trigger HTTP 431 on uWebSockets.
        val byName = LinkedHashMap<String, String>()
        listOf(watchUrl, "https://$host/", "https://api.$host/", "https://prd-socket.$host/")
            .mapNotNull { cm.getCookie(it) }
            .flatMap { it.split(';') }
            .map { it.trim() }
            .filter { '=' in it }
            .forEach { pair ->
                val name = pair.substringBefore('=').trim()
                if (name.isNotEmpty()) byName[name] = pair
            }
        if (byName.isEmpty()) return
        val allPairs = byName.values.toList()
        val socketPairs = byName.filterKeys { it in SOCKET_COOKIE_NAMES }.values.toList()

        listOfNotNull(
            watchUrl.toHttpUrlOrNull(),
            "https://$host/".toHttpUrlOrNull(),
            "https://api.$host/".toHttpUrlOrNull(),
        ).forEach { target ->
            val parsed = allPairs.mapNotNull { Cookie.parse(target, it) }
            if (parsed.isNotEmpty()) {
                runCatching { cookieJar.saveFromResponse(target, parsed) }
            }
        }
        "https://prd-socket.$host/".toHttpUrlOrNull()?.let { target ->
            val parsed = (if (socketPairs.isNotEmpty()) socketPairs else allPairs)
                .mapNotNull { Cookie.parse(target, it) }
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

    private val HOOK_SCRIPT = """
        (function() {
            if (window.__anxHooked) return;
            window.__anxHooked = true;
            var origFetch = window.fetch;
            window.fetch = function(input, init) {
                var url = '';
                var body = null;
                try {
                    url = typeof input === 'string' ? input : (input && input.url ? input.url : '');
                    if (url.indexOf('/api/auth/ws-token') !== -1 && init && typeof init.body === 'string') {
                        body = JSON.parse(init.body);
                        if (body.fingerprint) {
                            try { AnimeNexusTurnstile.onFingerprint(body.fingerprint); } catch (e) {}
                        }
                        if (body.turnstileToken) {
                            try { AnimeNexusTurnstile.onToken(body.turnstileToken, body.fingerprint || ''); } catch (e) {}
                        }
                    }
                } catch (e) {}
                var p = origFetch.apply(this, arguments);
                if (url.indexOf('/api/auth/ws-token') !== -1 && body && body.turnstileToken) {
                    return p.then(function(res) {
                        return res.clone().text().then(function(txt) {
                            try { AnimeNexusTurnstile.onAttestation(txt, body.fingerprint || ''); } catch (e) {}
                            // Prevent the watch page from opening a competing Socket.IO connection with this refId.
                            return new Response('{"error":"handled"}', { status: 500, headers: { 'Content-Type': 'application/json' } });
                        });
                    });
                }
                return p;
            };
        })();
    """.trimIndent()

    private fun isAllowedHost(host: String): Boolean = host == "anime.nexus" ||
        host.endsWith(".anime.nexus") ||
        host == "challenges.cloudflare.com" ||
        host.endsWith(".cloudflare.com") ||
        host.endsWith(".cloudflareinsights.com") ||
        host == "cdn.nexus" ||
        host.endsWith(".cdn.nexus")

    private val WIDGET_RECT_SCRIPT = """
        (function() {
            try {
                var fp = sessionStorage.getItem('current_fingerprint');
                if (fp) AnimeNexusTurnstile.onFingerprint(fp);
            } catch (e) {}
            var inp = document.querySelector('input[name="cf-turnstile-response"]');
            if (inp && inp.value) {
                try {
                    AnimeNexusTurnstile.onToken(inp.value, sessionStorage.getItem('current_fingerprint') || '');
                } catch (e) {}
            }
            var el = document.querySelector('.turnstile-container')
                || (inp && inp.parentElement)
                || document.querySelector('iframe[src*="challenges.cloudflare.com"]');
            if (!el) return null;
            // Pin the Turnstile container above any floating ads/overlays on the page.
            if (!el.dataset.anxPinned) {
                el.dataset.anxPinned = '1';
                el.style.setProperty('position', 'fixed', 'important');
                el.style.setProperty('top', '50%', 'important');
                el.style.setProperty('left', '50%', 'important');
                el.style.setProperty('transform', 'translate(-50%, -50%)', 'important');
                el.style.setProperty('z-index', '2147483647', 'important');
                el.style.setProperty('margin', '0', 'important');
                el.style.setProperty('background', 'transparent', 'important');
            }
            // Hide non-Cloudflare iframes that can overlap the challenge widget.
            document.querySelectorAll('iframe').forEach(function(f) {
                var src = f.getAttribute('src') || '';
                if (!el.contains(f) && src.indexOf('challenges.cloudflare.com') === -1) {
                    f.style.setProperty('display', 'none', 'important');
                }
            });
            var r = el.getBoundingClientRect();
            if (r.width < 20 || r.height < 20) return null;
            var dpr = window.devicePixelRatio || 1;
            var w = Math.min(r.width, 320);
            var h = Math.min(r.height, 160);
            var left = Math.round(r.left * dpr);
            var top = Math.round(r.top * dpr);
            var right = Math.round((r.left + w) * dpr);
            var bottom = Math.round((r.top + h) * dpr);
            return left + ',' + top + ',' + right + ',' + bottom;
        })();
    """.trimIndent()
}
