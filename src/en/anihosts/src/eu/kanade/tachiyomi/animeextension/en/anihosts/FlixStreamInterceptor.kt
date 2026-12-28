package eu.kanade.tachiyomi.animeextension.en.anihosts

import keiyoushi.source.stream.StreamInterceptor
import okhttp3.ConnectionPool
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

/**
 * In-process [StreamInterceptor] for FlixCloud ("Kaze") streams.
 *
 * ZERO `enc-dec.app`, ZERO `NanoHTTPD`, ZERO `ServerSocket`:
 * - Fetches encrypted `.m3u8` playlists directly from `fetch*.flixcloud.cc` (~25ms)
 *   and decrypts them locally via Base64 + XOR with the 32-byte key from `w_payload`.
 * - Fetches `key.bin` directly with `Origin`/`Referer: https://flixcloud.cc/` (~20ms).
 * - Serves AES-128 MPEG-TS segments directly from `fernbucket.cc` with `Content-Type: video/mp2t`.
 */
class FlixStreamInterceptor(private val sourceHeaders: () -> Headers) : StreamInterceptor {

    private val keys: MutableMap<String, ByteArray> = Collections.synchronizedMap(
        object : LinkedHashMap<String, ByteArray>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ByteArray>) = size > MAX_STREAMS
        },
    )

    private val fastClient by lazy {
        OkHttpClient.Builder()
            .readTimeout(12.seconds)
            .connectTimeout(5.seconds)
            .connectionPool(ConnectionPool(30, 2, TimeUnit.MINUTES))
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun registerStream(masterUrl: String, playlistKey: ByteArray) {
        keys[keyOf(masterUrl.toHttpUrl())] = playlistKey
    }

    override fun handles(url: HttpUrl): Boolean = keyOf(url) in keys

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val url = request.url.toString()
        val flixHeaders = sourceHeaders().newBuilder()
            .set("Accept", "*/*")
            .set("Origin", FLIX_CLOUD_URL)
            .set("Referer", "$FLIX_CLOUD_URL/")
            .set("Sec-Fetch-Dest", "empty")
            .set("Sec-Fetch-Mode", "cors")
            .set("Sec-Fetch-Site", "same-site")
            .removeAll("Accept-Encoding")
            .build()

        return try {
            when {
                url.contains(".m3u8") -> fetchPlaylist(request, flixHeaders)
                url.contains("key.bin") -> fastClient.newCall(request.newBuilder().headers(flixHeaders).build()).execute()
                else -> fetchSegment(request, flixHeaders)
            }
        } catch (e: SocketTimeoutException) {
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(503)
                .message("Service Unavailable")
                .body(e.toString().toResponseBody())
                .build()
        }
    }

    private fun fetchSegment(request: Request, flixHeaders: Headers): Response {
        val response = fastClient.newCall(request.newBuilder().headers(flixHeaders).build()).execute()
        if (!response.isSuccessful) return response
        // Segments on fernbucket.cc are standard AES-128 MPEG-TS disguised as .png/.webp.
        return response.newBuilder()
            .header("Content-Type", SEGMENT_TYPE.toString())
            .build()
    }

    private fun fetchPlaylist(request: Request, flixHeaders: Headers): Response {
        val response = fastClient.newCall(request.newBuilder().headers(flixHeaders).build()).execute()
        if (!response.isSuccessful) return response

        val rawBody = response.body.string()
        val xorKey = keys[keyOf(request.url)] ?: return response.newBuilder()
            .body(rawBody.toResponseBody(PLAYLIST_TYPE))
            .build()

        val plain = runCatching { FlixWasm.decryptPlaylist(rawBody, xorKey) }.getOrDefault(rawBody)
        val baseUrl = request.url

        val register = { uri: String ->
            val resolved = baseUrl.resolve(uri)?.toString() ?: uri
            runCatching { keys[keyOf(resolved.toHttpUrl())] = xorKey }
            resolved
        }

        val rewritten = plain.split("\n").joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> ""

                trimmed.startsWith("#") -> {
                    val uri = URI_REGEX.find(trimmed)?.groupValues?.get(1).orEmpty()
                    if (uri.isNotEmpty()) trimmed.replace(URI_REGEX) { "URI=\"${register(uri)}\"" } else trimmed
                }

                else -> register(trimmed)
            }
        }

        return response.newBuilder()
            .removeHeader("Content-Length")
            .removeHeader("Content-Encoding")
            .body(rewritten.toResponseBody(PLAYLIST_TYPE))
            .build()
    }

    private fun keyOf(url: HttpUrl): String = url.host + url.encodedPath.substringBeforeLast('/') + "/"

    companion object {
        const val FLIX_CLOUD_URL = "https://flixcloud.cc"
        private const val MAX_STREAMS = 256
        private val SEGMENT_TYPE = "video/mp2t".toMediaType()
        private val PLAYLIST_TYPE = "application/vnd.apple.mpegurl".toMediaType()
        private val URI_REGEX = Regex("""URI="(.*?)"""")
    }
}
