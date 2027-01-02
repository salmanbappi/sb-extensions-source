package keiyoushi.utils

import android.content.Context
import android.os.Build
import android.util.Log
import okhttp3.Interceptor
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap

/**
 * Shared zero-dependency crash and non-fatal error reporter built into `:core`.
 *
 * Automatically wired into [keiyoushi.source.AniSource] (OkHttp interceptor + `final override`
 * source methods). Completely inert (zero network calls) until configured with a write-only
 * ingest key (`INGEST_API_KEYS` — never embed `ADMIN_API_KEY` in APKs).
 */
object CrashTracker {
    const val DEFAULT_ENDPOINT = "https://accidents-programmes-blonde-forbes.trycloudflare.com"
    private const val INGEST_PATH = "/api/v1/crashes"
    private const val QUEUE_DIR = "crash_tracker_queue"
    private const val DEDUP_WINDOW_MS = 60_000L
    private const val DEFAULT_TIMEOUT_MS = 4_000
    private const val MAX_MESSAGE_LEN = 500
    private const val MAX_QUEUE_FLUSH = 10

    private val startTimeMs = System.currentTimeMillis()
    private val sessionId = UUID.randomUUID().toString()
    private val dedupCache = ConcurrentHashMap<String, Long>()

    @Volatile private var deviceId: String = sessionId

    @Volatile private var appContext: Context? = null

    @Volatile private var endpointUrl: String = DEFAULT_ENDPOINT + INGEST_PATH

    @Volatile private var defaultAppName: String = "sb-extensions"

    @Volatile private var apiKey: String = ""

    @Volatile private var defaultVersionName: String = ""

    @Volatile private var defaultVersionCode: String = ""

    @Volatile private var buildType: String = "release"

    @Volatile private var commitSha: String = ""

    @Volatile private var gitBranch: String = ""

    @Volatile private var projectTag: String = "sb-extensions-source"

    @Volatile private var initialized: Boolean = false

    @Volatile private var uncaughtInstalled: Boolean = false

    @Volatile var currentComponent: String = ""

    fun init(
        apiKey: String,
        appName: String = "sb-extensions",
        endpoint: String = DEFAULT_ENDPOINT,
        context: Context? = null,
        versionName: String = "",
        versionCode: String = "",
        buildType: String = "release",
        commitSha: String = "",
        gitBranch: String = "",
        projectTag: String = "sb-extensions-source",
        enableUncaughtHandler: Boolean = false,
    ) {
        if (apiKey.isBlank()) return
        this.apiKey = apiKey.trim()
        this.defaultAppName = sanitizeAppName(appName)
        this.endpointUrl = endpoint.trimEnd('/') + INGEST_PATH
        this.appContext = context?.applicationContext
        this.defaultVersionName = versionName
        this.defaultVersionCode = versionCode
        this.buildType = buildType.ifBlank { "release" }
        this.commitSha = commitSha
        this.gitBranch = gitBranch
        this.projectTag = projectTag
        this.initialized = true

        if (appContext != null) {
            deviceId = loadOrCreateDeviceId(appContext!!)
            flushPendingAsync()
        }
        if (enableUncaughtHandler && !uncaughtInstalled) {
            installUncaughtHandler()
        }
    }

    fun isEnabled(): Boolean = initialized && apiKey.isNotBlank()

    fun sanitizeAppName(raw: String): String = raw
        .lowercase(Locale.US)
        .replace(Regex("[^a-z0-9_-]+"), "-")
        .trim('-')
        .ifBlank { "sb-extensions" }

    fun reportNonFatal(
        throwable: Throwable,
        component: String = currentComponent,
        appName: String = defaultAppName,
        versionName: String = defaultVersionName,
        versionCode: String = defaultVersionCode,
        severity: String = "error",
        tags: Map<String, String> = emptyMap(),
        metadata: Map<String, Any?> = emptyMap(),
    ) {
        if (!isEnabled() || throwable is CancellationException) return
        val rawMsg = throwable.message ?: throwable.toString()
        if (rawMsg.contains("has no stream for this title", ignoreCase = true)) return
        sendAsync(
            appName = sanitizeAppName(appName),
            versionName = versionName,
            versionCode = versionCode,
            severity = severity,
            errorType = throwable.javaClass.simpleName.ifBlank { "Exception" },
            message = redact(rawMsg),
            stackTrace = redact(Log.getStackTraceString(throwable)),
            component = component,
            tags = tags,
            metadata = metadata,
            persistOnFail = appContext != null,
        )
    }

    fun reportMessage(
        message: String,
        errorType: String = "ExtensionError",
        component: String = currentComponent,
        appName: String = defaultAppName,
        versionName: String = defaultVersionName,
        versionCode: String = defaultVersionCode,
        severity: String = "warning",
        stackTrace: String = "",
        tags: Map<String, String> = emptyMap(),
        metadata: Map<String, Any?> = emptyMap(),
    ) {
        if (!isEnabled()) return
        sendAsync(
            appName = sanitizeAppName(appName),
            versionName = versionName,
            versionCode = versionCode,
            severity = severity,
            errorType = errorType,
            message = redact(message),
            stackTrace = redact(stackTrace),
            component = component,
            tags = tags,
            metadata = metadata,
            persistOnFail = false,
        )
    }

    /**
     * Wraps a source call, reporting unexpected exceptions and rethrowing them unchanged.
     * Skips [CancellationException] and [UnsupportedOperationException] to avoid noise.
     */
    inline fun <T> trackCall(
        component: String,
        appName: String = "",
        versionName: String = "",
        versionCode: String = "",
        tags: Map<String, String> = emptyMap(),
        metadata: Map<String, Any?> = emptyMap(),
        block: () -> T,
    ): T = try {
        block()
    } catch (t: Throwable) {
        if (
            isEnabled() &&
            t !is CancellationException &&
            t !is UnsupportedOperationException &&
            t !is IOException
        ) {
            reportNonFatal(
                throwable = t,
                component = component,
                appName = appName,
                versionName = versionName,
                versionCode = versionCode,
                tags = tags,
                metadata = metadata,
            )
        }
        throw t
    }

    /**
     * OkHttp interceptor attached automatically by [keiyoushi.source.AniSource.client].
     * Captures HTTP 4xx/5xx responses, DNS/SSL/timeout errors, and HTML responses on `/api/` paths.
     */
    fun networkInterceptor(
        appNameProvider: () -> String = { defaultAppName },
        versionNameProvider: () -> String = { defaultVersionName },
        versionCodeProvider: () -> String = { defaultVersionCode },
        tagsProvider: () -> Map<String, String> = { emptyMap() },
        component: String = "network",
    ): Interceptor = Interceptor { chain ->
        val request = chain.request()
        if (!isEnabled()) {
            return@Interceptor chain.proceed(request)
        }

        val host = request.url.host.lowercase(Locale.US)
        val urlStr = redact(request.url.toString())
        val startNs = System.nanoTime()
        val response = try {
            chain.proceed(request)
        } catch (e: IOException) {
            if (
                !chain.call().isCanceled() &&
                !e.message.equals("Canceled", ignoreCase = true) &&
                !isLoopbackHost(host) &&
                !isPrivateIpv4Host(host)
            ) {
                val latencyMs = (System.nanoTime() - startNs) / 1_000_000L
                reportNonFatal(
                    throwable = e,
                    component = component,
                    appName = appNameProvider(),
                    versionName = versionNameProvider(),
                    versionCode = versionCodeProvider(),
                    severity = "error",
                    tags = tagsProvider() + mapOf("method" to request.method),
                    metadata = mapOf(
                        "url" to urlStr,
                        "latency_ms" to latencyMs,
                    ),
                )
            }
            throw e
        }

        try {
            if (isPrivateIpv4Host(host)) {
                return@Interceptor response
            }
            val latencyMs = (System.nanoTime() - startNs) / 1_000_000L
            val contentType = response.header("Content-Type").orEmpty()
            val encodedPath = request.url.encodedPath
            val isApiHtml = response.isSuccessful &&
                encodedPath.contains("/api/") &&
                contentType.contains("text/html", ignoreCase = true)

            if (response.code >= 400 || isApiHtml) {
                if (shouldSuppressHttpReport(host, encodedPath, response.code)) {
                    return@Interceptor response
                }
                val basePath = request.url.newBuilder().query(null).fragment(null).build().toString()
                val errorType = if (isApiHtml) "UnexpectedHtmlResponse" else "Http${response.code}"
                val msg = if (isApiHtml) {
                    "HTTP ${response.code} returned HTML for API path: $basePath"
                } else {
                    "HTTP ${response.code} ${response.message} for $basePath"
                }
                reportMessage(
                    message = msg,
                    errorType = errorType,
                    component = component,
                    appName = appNameProvider(),
                    versionName = versionNameProvider(),
                    versionCode = versionCodeProvider(),
                    severity = if (response.code >= 500 || isApiHtml) "error" else "warning",
                    tags = tagsProvider() + mapOf(
                        "method" to request.method,
                        "status" to response.code.toString(),
                    ),
                    metadata = mapOf(
                        "url" to urlStr,
                        "content_type" to contentType,
                        "latency_ms" to latencyMs,
                    ),
                )
            }
        } catch (_: Throwable) {
            // Never interfere with the response path.
        }
        response
    }

    private fun isLoopbackHost(host: String): Boolean = host == "127.0.0.1" || host == "localhost" || host == "::1"

    private fun isPrivateIpv4Host(host: String): Boolean {
        val parts = host.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull()?.takeIf { it in 0..255 } ?: return false
        val b = parts[1].toIntOrNull()?.takeIf { it in 0..255 } ?: return false
        parts[2].toIntOrNull()?.takeIf { it in 0..255 } ?: return false
        parts[3].toIntOrNull()?.takeIf { it in 0..255 } ?: return false
        return a == 10 ||
            (a == 172 && b in 16..31) ||
            (a == 192 && b == 168)
    }

    private fun shouldSuppressHttpReport(host: String, encodedPath: String, code: Int): Boolean {
        if (encodedPath.contains("/tracking", ignoreCase = true)) return true
        if (code == 404 && host == "graphql.anilist.co") return true
        if (code == 416 && host.endsWith(".invalid")) return true
        if (code == 404 || code == 410 || code == 472) {
            val lowerPath = encodedPath.lowercase(Locale.US)
            val isOptionalAsset = lowerPath.endsWith(".ttf") ||
                lowerPath.endsWith(".otf") ||
                lowerPath.endsWith(".woff") ||
                lowerPath.endsWith(".woff2") ||
                lowerPath.endsWith(".vtt")
            if (isOptionalAsset) return true
            if ((code == 410 || code == 472) && host.endsWith(".phncdn.com")) return true
        }
        return false
    }

    private fun loadOrCreateDeviceId(ctx: Context): String = runCatching {
        val file = File(ctx.filesDir, "crash_tracker_device_id")
        if (file.isFile) {
            val existing = file.readText().trim()
            if (existing.isNotBlank()) return existing
        }
        val created = UUID.randomUUID().toString()
        file.writeText(created)
        created
    }.getOrDefault(sessionId)

    private fun installUncaughtHandler() {
        uncaughtInstalled = true
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            try {
                if (isEnabled()) {
                    val payload = buildPayload(
                        appName = defaultAppName,
                        versionName = defaultVersionName,
                        versionCode = defaultVersionCode,
                        severity = "fatal",
                        errorType = throwable.javaClass.simpleName.ifBlank { "Crash" },
                        message = redact(throwable.message ?: throwable.toString()),
                        stackTrace = redact(Log.getStackTraceString(throwable)),
                        component = currentComponent,
                        tags = mapOf("thread" to thread.name),
                        metadata = emptyMap(),
                    )
                    if (appContext != null) {
                        persist(payload)
                        flushPendingSync(timeoutMs = 2_500)
                    } else {
                        post(payload, timeoutMs = 2_500)
                    }
                }
            } catch (_: Throwable) {
                // Never crash inside the crash handler.
            } finally {
                prev?.uncaughtException(thread, throwable)
            }
        }
    }

    private fun isDuplicate(key: String): Boolean {
        val now = System.currentTimeMillis()
        val last = dedupCache.put(key, now)
        if (dedupCache.size > 200) {
            dedupCache.entries.removeIf { (now - it.value) >= DEDUP_WINDOW_MS }
        }
        return last != null && (now - last) < DEDUP_WINDOW_MS
    }

    internal fun redact(input: String): String = input
        .replace(
            Regex("(?i)(bearer|token|api[_-]?key|password|passwd|secret|cookie|authorization)[=:\\s]+[^\\s&\"',;]+"),
            "$1=[redacted]",
        )
        .replace(
            Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}"),
            "[email-redacted]",
        )
        .replace(
            Regex("(?i)([?&](?:token|key|api_key|apikey|sig|signature|auth|password|cookie)=)[^&\\s\"']+"),
            "$1[redacted]",
        )

    private fun buildPayload(
        appName: String,
        versionName: String,
        versionCode: String,
        severity: String,
        errorType: String,
        message: String,
        stackTrace: String,
        component: String,
        tags: Map<String, String>,
        metadata: Map<String, Any?>,
    ): JSONObject = JSONObject().apply {
        put("app_name", sanitizeAppName(appName))
        if (versionName.isNotBlank()) put("version_name", versionName)
        if (versionCode.isNotBlank()) put("version_code", versionCode)
        put("severity", severity)
        put("error_type", errorType)
        put("message", message.take(MAX_MESSAGE_LEN))
        put("stack_trace", stackTrace)
        put("component", component)
        val mergedTags = LinkedHashMap<String, String>()
        if (projectTag.isNotBlank()) mergedTags["project"] = projectTag
        mergedTags.putAll(tags)
        put("tags", JSONObject(mergedTags))
        if (metadata.isNotEmpty()) {
            put("metadata", JSONObject(metadata.mapValues { (_, v) -> v?.let { redact(it.toString()) } }))
        }
    }

    private fun sendAsync(
        appName: String,
        versionName: String,
        versionCode: String,
        severity: String,
        errorType: String,
        message: String,
        stackTrace: String,
        component: String,
        tags: Map<String, String>,
        metadata: Map<String, Any?>,
        persistOnFail: Boolean,
    ) {
        val topFrames = stackTrace.lineSequence().take(3).joinToString("|")
        val dedupKey = "$appName|$errorType|${message.take(120)}|$topFrames"
        if (severity != "fatal" && severity != "crash" && isDuplicate(dedupKey)) return

        val payload = buildPayload(
            appName = appName,
            versionName = versionName,
            versionCode = versionCode,
            severity = severity,
            errorType = errorType,
            message = message,
            stackTrace = stackTrace,
            component = component,
            tags = tags,
            metadata = metadata,
        )

        Thread({
            if (!post(payload) && persistOnFail) {
                persist(payload)
            }
        }, "crash-tracker-send").apply {
            isDaemon = true
            start()
        }
    }

    private fun persist(payload: JSONObject) {
        val ctx = appContext ?: return
        try {
            val dir = File(ctx.filesDir, QUEUE_DIR).apply { mkdirs() }
            File(dir, "crash-${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}.json")
                .writeText(payload.toString())
        } catch (_: Throwable) {
            // Best-effort offline queueing.
        }
    }

    private fun flushPendingAsync() {
        Thread({ flushPendingSync(timeoutMs = 5_000) }, "crash-tracker-flush").apply {
            isDaemon = true
            start()
        }
    }

    private fun flushPendingSync(timeoutMs: Int) {
        val ctx = appContext ?: return
        val dir = File(ctx.filesDir, QUEUE_DIR)
        if (!dir.isDirectory) return
        dir.listFiles()?.sortedBy { it.name }?.take(MAX_QUEUE_FLUSH)?.forEach { file ->
            try {
                if (post(JSONObject(file.readText()), timeoutMs)) {
                    file.delete()
                }
            } catch (_: Throwable) {
                // Keep or skip corrupted file safely without crashing.
            }
        }
    }

    private fun post(payload: JSONObject, timeoutMs: Int = DEFAULT_TIMEOUT_MS): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val app = payload.optString("app_name", defaultAppName).ifBlank { defaultAppName }
            val vName = payload.optString("version_name", defaultVersionName)
            val vCode = payload.optString("version_code", defaultVersionCode)
            val comp = payload.optString("component", "")

            conn = (URL(endpointUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("User-Agent", "sb-extensions-CrashTracker/1.0")
                setRequestProperty("X-API-Key", apiKey)
                setRequestProperty("X-App-Name", app)
                setRequestProperty("X-App-Platform", "android")
                setRequestProperty("X-Environment", if (buildType == "debug") "debug" else "production")
                setRequestProperty("X-Severity", payload.optString("severity", "error"))
                setRequestProperty("X-Error-Type", payload.optString("error_type", "Exception"))
                if (vName.isNotBlank()) setRequestProperty("X-App-Version", vName)
                if (vCode.isNotBlank()) setRequestProperty("X-App-Build", vCode)
                setRequestProperty("X-Build-Type", buildType)
                if (commitSha.isNotBlank()) setRequestProperty("X-Commit-Sha", commitSha)
                if (gitBranch.isNotBlank()) setRequestProperty("X-Git-Branch", gitBranch)
                setRequestProperty("X-Session-Id", sessionId)
                setRequestProperty("X-Device-Id", deviceId)
                if (comp.isNotBlank()) setRequestProperty("X-Component", comp)

                // Device context headers (safe without extra permissions)
                if (Build.BRAND.isNotBlank()) setRequestProperty("X-Device-Brand", Build.BRAND)
                if (Build.MODEL.isNotBlank()) setRequestProperty("X-Device-Model", Build.MODEL)
                setRequestProperty("X-OS-Version", "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
                Build.SUPPORTED_ABIS.firstOrNull()?.takeIf { it.isNotBlank() }?.let {
                    setRequestProperty("X-OS-Arch", it)
                }
                setRequestProperty("X-Locale", Locale.getDefault().toLanguageTag())
                appContext?.resources?.displayMetrics?.let { dm ->
                    setRequestProperty("X-Screen-Size", "${dm.widthPixels}x${dm.heightPixels}")
                }
                setRequestProperty("X-Free-Memory", "${Runtime.getRuntime().freeMemory() / (1024 * 1024)}MB")
                setRequestProperty("X-App-Uptime-Ms", (System.currentTimeMillis() - startTimeMs).toString())
            }

            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            conn.responseCode in 200..299
        } catch (_: Throwable) {
            false
        } finally {
            conn?.disconnect()
        }
    }
}
