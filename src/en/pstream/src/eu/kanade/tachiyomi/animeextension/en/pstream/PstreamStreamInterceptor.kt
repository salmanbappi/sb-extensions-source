package eu.kanade.tachiyomi.animeextension.en.pstream

import keiyoushi.source.stream.StreamInterceptor
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.buffer
import java.util.Collections

/**
 * Intercepts HLS playlists and segments through AniSource's built-in OkHttp stream proxy
 * (no local NanoHTTPD server) to remove image/jpeg obfuscation and rewrite Content-Type to
 * `video/mp2t`.
 */
class PstreamStreamInterceptor : StreamInterceptor {

    private val allowedHosts: MutableSet<String> = Collections.newSetFromMap(
        Collections.synchronizedMap(
            object : LinkedHashMap<String, Boolean>(32, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>) = size > MAX_HOSTS
            },
        ),
    )

    fun registerUrl(url: String) {
        url.toHttpUrlOrNull()?.host?.let { allowedHosts.add(it.lowercase()) }
    }

    override fun handles(url: HttpUrl): Boolean = url.host.lowercase() in allowedHosts

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val response = chain.proceed(request)
        if (!response.isSuccessful) return response

        val url = request.url.toString()
        val contentType = response.header("Content-Type").orEmpty().lowercase()

        if (isPlaylist(url, contentType)) {
            val body = response.body.string()
            // Register child variant/segment hosts so they are also intercepted.
            body.lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("http://") || it.startsWith("https://") }
                .forEach(::registerUrl)
            return response.newBuilder()
                .header("Content-Type", M3U8_MEDIA_TYPE)
                .body(body.toResponseBody(M3U8_MEDIA_TYPE.toMediaType()))
                .build()
        }

        val isDisguisedSegment = contentType.startsWith("image/") ||
            contentType.contains("octet-stream") ||
            DISGUISED_EXT_REGEX.containsMatchIn(url)

        if (!isDisguisedSegment) return response

        val source = response.body.source()
        val peekBytes = source.peek().run {
            request(MAX_PROBE_BYTES.toLong())
            buffer.readByteArray(minOf(buffer.size, MAX_PROBE_BYTES.toLong()))
        }

        val skipBytes = findTsSyncOffset(peekBytes)
        if (skipBytes < 0) return response

        val rawStream = if (skipBytes == 0) {
            source
        } else {
            object : ForwardingSource(source) {
                private var skipped = false

                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (!skipped) {
                        skipped = true
                        var remaining = skipBytes.toLong()
                        val discard = Buffer()
                        while (remaining > 0L) {
                            val n = super.read(discard, remaining)
                            if (n == -1L) return -1L
                            remaining -= n
                        }
                        discard.clear()
                    }
                    return super.read(sink, byteCount)
                }
            }.buffer()
        }

        val newLength = response.body.contentLength().let { len ->
            if (len > 0L && skipBytes > 0) (len - skipBytes).coerceAtLeast(0L) else len
        }

        return response.newBuilder()
            .header("Content-Type", TS_MEDIA_TYPE)
            .apply {
                if (newLength >= 0L) header("Content-Length", newLength.toString())
            }
            .body(rawStream.asResponseBody(TS_MEDIA_TYPE.toMediaType(), newLength))
            .build()
    }

    private fun isPlaylist(url: String, contentType: String): Boolean =
        M3U8_REGEX.containsMatchIn(url) || contentType.contains("mpegurl")

    private fun findTsSyncOffset(bytes: ByteArray): Int {
        if (bytes.isEmpty()) return -1
        if (bytes[0] == TS_SYNC_BYTE) return 0
        for (i in 1 until bytes.size) {
            if (bytes[i] == TS_SYNC_BYTE) {
                // Confirm a second sync byte 188 bytes later when we have enough bytes.
                val next = i + TS_PACKET_SIZE
                if (next >= bytes.size || bytes[next] == TS_SYNC_BYTE) return i
            }
        }
        return -1
    }

    companion object {
        private const val MAX_HOSTS = 64
        private const val MAX_PROBE_BYTES = 512
        private const val TS_SYNC_BYTE = 0x47.toByte()
        private const val TS_PACKET_SIZE = 188
        private const val M3U8_MEDIA_TYPE = "application/vnd.apple.mpegurl"
        private const val TS_MEDIA_TYPE = "video/mp2t"
        private val M3U8_REGEX = Regex("""\.m3u8($|\?|#)""", RegexOption.IGNORE_CASE)
        private val DISGUISED_EXT_REGEX = Regex("""\.(jpe?g|png|webp|gif|bmp)($|\?|#)""", RegexOption.IGNORE_CASE)
    }
}
