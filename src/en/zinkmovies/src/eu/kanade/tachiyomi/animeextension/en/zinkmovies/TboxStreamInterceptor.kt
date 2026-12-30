package eu.kanade.tachiyomi.animeextension.en.zinkmovies

import keiyoushi.source.stream.StreamInterceptor
import keiyoushi.zip.Entry
import keiyoushi.zip.fixedLength
import keiyoushi.zip.readZipEntry
import keiyoushi.zip.zipDirectory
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
import okio.buffer
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * Serves the single MKV entry of a TBOX ZIP archive as a progressive stream.
 * The video URL points at a placeholder host; AniSource's local stream proxy
 * routes requests here, where ranges are mapped into the compressed entry.
 */
class TboxStreamInterceptor(
    private val clientProvider: () -> OkHttpClient,
    private val headersProvider: () -> Headers,
) : StreamInterceptor {

    private data class ZipInfo(val entry: Entry, val size: Long)

    private val cache = ConcurrentHashMap<String, ZipInfo>()

    private val upstreamHeaders: Headers
        get() = headersProvider().newBuilder()
            .set("User-Agent", USER_AGENT)
            .set("Accept-Encoding", "identity")
            .build()

    override fun handles(url: HttpUrl): Boolean =
        url.host.equals(HOST, ignoreCase = true) && url.encodedPath == PATH

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val zipUrl = request.url.queryParameter("url") ?: return error(request, 400, "Bad Request")
        if (!zipUrl.startsWith("http://") && !zipUrl.startsWith("https://")) {
            return error(request, 400, "Bad Request")
        }
        val method = request.method
        if (!method.equals("GET", ignoreCase = true) && !method.equals("HEAD", ignoreCase = true)) {
            return error(request, 405, "Method Not Allowed")
        }

        val info = try {
            zipInfo(zipUrl)
        } catch (e: Exception) {
            null
        } ?: return error(request, 502, "Bad Gateway")
        val total = info.size
        if (total <= 0L) return error(request, 502, "Bad Gateway")

        val range = try {
            parseRange(request.header("Range"), total)
        } catch (e: IllegalArgumentException) {
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(416)
                .message("Range Not Satisfiable")
                .header("Content-Range", "bytes */$total")
                .body(ByteArray(0).toResponseBody(VIDEO_TYPE))
                .build()
        }
        val start = range?.first ?: 0L
        val endExclusive = range?.second ?: total
        val length = endExclusive - start
        if (length <= 0L) return error(request, 416, "Range Not Satisfiable")

        if (method.equals("HEAD", ignoreCase = true)) {
            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(if (range != null) 206 else 200)
                .message(if (range != null) "Partial Content" else "OK")
                .headers(responseHeaders(start, endExclusive, total, length, range != null))
                .body(ByteArray(0).toResponseBody(VIDEO_TYPE))
                .build()
        }

        val source = try {
            clientProvider().readZipEntry(zipUrl, info.entry, upstreamHeaders)
        } catch (e: Exception) {
            return error(request, 502, "Bad Gateway")
        }
        if (start > 0L) {
            try {
                source.skip(start)
            } catch (e: IOException) {
                source.close()
                return error(request, 502, "Bad Gateway")
            }
        }
        val body = source.fixedLength(length).buffer().asResponseBody(VIDEO_TYPE, length)
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(if (range != null) 206 else 200)
            .message(if (range != null) "Partial Content" else "OK")
            .headers(responseHeaders(start, endExclusive, total, length, range != null))
            .body(body)
            .build()
    }

    private fun responseHeaders(start: Long, endExclusive: Long, total: Long, length: Long, partial: Boolean): Headers =
        Headers.Builder()
            .add("Content-Type", VIDEO_TYPE.toString())
            .add("Accept-Ranges", "bytes")
            .add("Content-Length", length.toString())
            .apply {
                if (partial) add("Content-Range", "bytes $start-${endExclusive - 1}/$total")
            }
            .build()

    private fun zipInfo(zipUrl: String): ZipInfo? {
        cache[zipUrl]?.let { return it }
        val client = clientProvider()
        val zipHeaders = upstreamHeaders
        val directory = client.zipDirectory(zipUrl, zipHeaders)
        val entry = directory.entries.firstOrNull { it.method == 0 || it.method == 8 } ?: return null
        val cdOffset = directory.cdOffset
        val cdRequest = Request.Builder()
            .url(zipUrl)
            .headers(zipHeaders)
            .header("Range", "bytes=$cdOffset-${cdOffset + 4095}")
            .build()
        val cdBytes = client.newCall(cdRequest).execute().use { response ->
            if (!response.isSuccessful) ByteArray(0) else response.body.bytes()
        }
        if (cdBytes.size < 46 || readUInt32(cdBytes, 0) != CENTRAL_DIRECTORY_SIGNATURE) return null
        val uncompressed = readUInt32(cdBytes, 24)
        val nameLength = readUInt16(cdBytes, 28)
        val extraLength = readUInt16(cdBytes, 30)
        val size = if (uncompressed != ZIP64_SENTINEL) {
            uncompressed
        } else {
            zip64UncompressedSize(cdBytes, 46 + nameLength, extraLength) ?: return null
        }
        if (size <= 0L) return null
        return ZipInfo(entry, size).also { cache[zipUrl] = it }
    }

    private fun zip64UncompressedSize(cd: ByteArray, extraStart: Int, extraLength: Int): Long? {
        var p = extraStart
        val end = extraStart + extraLength
        while (p + 4 <= end) {
            val id = readUInt16(cd, p)
            val size = readUInt16(cd, p + 2)
            if (id == 1 && p + 12 <= end && size >= 8) return readUInt64(cd, p + 4)
            p += 4 + size
        }
        return null
    }

    private fun parseRange(header: String?, size: Long): Pair<Long, Long>? {
        if (header.isNullOrBlank()) return null
        if (!header.startsWith("bytes=", ignoreCase = true)) throw IllegalArgumentException("Unsupported range")
        val value = header.substring(5).trim()
        if (',' in value) throw IllegalArgumentException("Multiple ranges")
        val dash = value.indexOf('-')
        if (dash < 0) throw IllegalArgumentException("Malformed range")
        val startText = value.substring(0, dash).trim()
        val endText = value.substring(dash + 1).trim()
        if (startText.isEmpty()) {
            val suffix = endText.toLongOrNull()?.takeIf { it > 0 } ?: throw IllegalArgumentException("Malformed suffix")
            return maxOf(0L, size - suffix) to size
        }
        val start = startText.toLongOrNull()?.takeIf { it >= 0L } ?: throw IllegalArgumentException("Malformed start")
        if (start >= size) throw IllegalArgumentException("Range starts past end")
        val endInclusive = if (endText.isEmpty()) {
            size - 1
        } else {
            endText.toLongOrNull()?.coerceAtMost(size - 1) ?: throw IllegalArgumentException("Malformed end")
        }
        if (endInclusive < start) throw IllegalArgumentException("Empty range")
        return start to endInclusive + 1
    }

    private fun readUInt16(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun readUInt32(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFF) or
            ((b[off + 1].toLong() and 0xFF) shl 8) or
            ((b[off + 2].toLong() and 0xFF) shl 16) or
            ((b[off + 3].toLong() and 0xFF) shl 24)

    private fun readUInt64(b: ByteArray, off: Int): Long {
        var value = 0L
        for (i in 7 downTo 0) value = (value shl 8) or (b[off + i].toLong() and 0xFF)
        return value
    }

    private fun error(request: Request, code: Int, message: String): Response = Response.Builder()
        .request(request)
        .protocol(Protocol.HTTP_1_1)
        .code(code)
        .message(message)
        .body(message.toResponseBody(null))
        .build()

    companion object {
        const val HOST = "tbox-stream.invalid"
        const val PATH = "/zip"
        private const val CENTRAL_DIRECTORY_SIGNATURE = 0x02014b50L
        private const val ZIP64_SENTINEL = 0xFFFFFFFFL
        private const val USER_AGENT = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/159.0.0.0 Mobile Safari/537.36"
        private val VIDEO_TYPE = "video/x-matroska".toMediaType()
    }
}
