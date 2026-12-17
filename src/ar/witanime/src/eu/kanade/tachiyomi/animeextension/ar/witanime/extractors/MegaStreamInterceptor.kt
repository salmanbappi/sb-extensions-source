package eu.kanade.tachiyomi.animeextension.ar.witanime.extractors

import keiyoushi.source.stream.StreamInterceptor
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.ForwardingSource
import okio.Source
import okio.buffer
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * MEGA stores file bytes AES-CTR encrypted. The public API returns an encrypted
 * download URL; [MegaExtractor] registers its key here so AniSource's stream
 * proxy can transparently decrypt the MP4 for the player.
 */
class MegaStreamInterceptor : StreamInterceptor {
    private data class FileInfo(val key: ByteArray, val size: Long)

    private val files = ConcurrentHashMap<String, FileInfo>()
    private val upstreamClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    fun register(url: HttpUrl, key: ByteArray, size: Long) {
        files[url.toString()] = FileInfo(key, size)
    }

    override fun handles(url: HttpUrl): Boolean = files.containsKey(url.toString())

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val info = files[request.url.toString()] ?: return chain.proceed(request)
        if (!request.method.equals("GET", ignoreCase = true) &&
            !request.method.equals("HEAD", ignoreCase = true)
        ) {
            return chain.proceed(request)
        }

        val range = try {
            parseRange(request.header("Range"), info.size)
        } catch (_: IllegalArgumentException) {
            return error(request, 416, "Range Not Satisfiable")
        }
        val start = range?.first ?: 0L
        val endExclusive = range?.second ?: info.size
        if (info.size <= 0L || start >= info.size || endExclusive <= start) {
            return error(request, 416, "Range Not Satisfiable")
        }

        // AES-CTR can only start on a 16-byte block. Fetch the containing block
        // and discard the few leading bytes after decrypting it.
        val alignedStart = start - start % 16L
        val upstream = try {
            upstreamClient.newCall(
                Request.Builder()
                    .url(request.url)
                    .header("Range", "bytes=$alignedStart-${endExclusive - 1}")
                    .header("Accept", "*/*")
                    .header("Accept-Encoding", "identity")
                    .header("User-Agent", request.header("User-Agent") ?: DEFAULT_USER_AGENT)
                    .method(request.method, null)
                    .build(),
            ).execute()
        } catch (_: IOException) {
            return error(request, 503, "Service Unavailable")
        }

        if (!upstream.isSuccessful || upstream.code != 206) {
            upstream.close()
            return error(request, 502, "Bad Gateway")
        }

        val length = endExclusive - start
        val body = if (request.method.equals("HEAD", ignoreCase = true)) {
            upstream.close()
            ByteArray(0).toResponseBody(VIDEO_TYPE)
        } else {
            val source = MegaDecryptSource(
                upstream = upstream.body.source(),
                key = info.key,
                alignedStart = alignedStart,
                skip = (start - alignedStart).toInt(),
            )
            source.buffer().asResponseBody(VIDEO_TYPE, length)
        }

        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(if (range != null) 206 else 200)
            .message(if (range != null) "Partial Content" else "OK")
            .headers(
                Headers.Builder()
                    .add("Content-Type", VIDEO_TYPE.toString())
                    .add("Accept-Ranges", "bytes")
                    .add("Content-Length", length.toString())
                    .apply {
                        if (range != null) {
                            add("Content-Range", "bytes $start-${endExclusive - 1}/${info.size}")
                        }
                    }
                    .build(),
            )
            .body(body)
            .build()
    }

    /** Returns [start, endExclusive], or null when the request has no Range header. */
    private fun parseRange(header: String?, size: Long): Pair<Long, Long>? {
        if (header.isNullOrBlank()) return null
        if (!header.startsWith("bytes=", ignoreCase = true)) {
            throw IllegalArgumentException("Unsupported range unit")
        }
        val value = header.substringAfter("=").trim()
        if (value.contains(',')) throw IllegalArgumentException("Multiple ranges are unsupported")
        val dash = value.indexOf('-')
        if (dash < 0) throw IllegalArgumentException("Malformed range")
        val startText = value.substring(0, dash).trim()
        val endText = value.substring(dash + 1).trim()

        if (startText.isEmpty()) {
            val suffix = endText.toLongOrNull()?.takeIf { it > 0 }
                ?: throw IllegalArgumentException("Malformed suffix range")
            return maxOf(0L, size - suffix) to size
        }

        val start = startText.toLongOrNull()?.takeIf { it >= 0 }
            ?: throw IllegalArgumentException("Malformed range start")
        if (start >= size) throw IllegalArgumentException("Range starts past end of file")
        val endInclusive = endText.toLongOrNull()
            ?.coerceAtMost(size - 1)
            ?: if (endText.isEmpty()) size - 1 else throw IllegalArgumentException("Malformed range end")
        if (endInclusive < start) throw IllegalArgumentException("Empty range")
        return start to (endInclusive + 1)
    }

    private fun error(request: Request, code: Int, message: String): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(message)
        .body(message.toResponseBody(null))
        .build()

    private class MegaDecryptSource(
        upstream: Source,
        key: ByteArray,
        alignedStart: Long,
        private var skip: Int,
    ) : ForwardingSource(upstream) {
        private val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
            val aesKey = ByteArray(16) { (key[it].toInt() xor key[it + 16].toInt()).toByte() }
            val iv = ByteArray(16)
            key.copyInto(iv, 0, 16, 24)
            var blocks = alignedStart / 16
            for (i in 15 downTo 8) {
                iv[i] = (blocks and 0xff).toByte()
                blocks = blocks ushr 8
            }
            init(Cipher.DECRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(iv))
        }

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (byteCount == 0L) return 0L
            while (true) {
                val temp = Buffer()
                val read = super.read(temp, byteCount + skip)
                if (read == -1L) return -1L
                val encrypted = temp.readByteArray()
                val plain = cipher.update(encrypted) ?: ByteArray(0)
                var offset = 0
                if (skip > 0) {
                    val discard = minOf(skip, plain.size)
                    skip -= discard
                    offset = discard
                }
                if (offset < plain.size) {
                    sink.write(plain, offset, plain.size - offset)
                    return (plain.size - offset).toLong()
                }
            }
        }
    }

    companion object {
        private val VIDEO_TYPE = "video/mp4".toMediaType()
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    }
}
