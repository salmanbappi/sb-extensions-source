package eu.kanade.tachiyomi.animeextension.bn.cineplexbd

import keiyoushi.source.stream.StreamInterceptor
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/**
 * Cineplex serves every media connection at roughly 2.3 Mbit/s, which is below the bitrate of its 1080p
 * sources, so a single connection can never fill the player buffer. Fetching the same bytes as parallel
 * ranges and serving them in order lifts the stream to the aggregate of the connections.
 */
internal class CineplexStream(
    client: OkHttpClient,
    private val cookie: () -> String,
    private val referer: () -> String,
    private val enabled: () -> Boolean,
) : StreamInterceptor {

    private val chunkClient = client.newBuilder()
        .callTimeout(CHUNK_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private val pool: ExecutorService = Executors.newFixedThreadPool(CONNECTIONS) { runnable ->
        Thread(runnable, "cineplex-stream").apply { isDaemon = true }
    }

    override fun handles(url: HttpUrl): Boolean {
        val host = url.host
        if (host != "cineplexbd.net" && !host.endsWith(".cineplexbd.net")) return false
        if (host.startsWith("data")) return true
        val path = url.encodedPath
        return path.startsWith("/v/") || path.startsWith("/ondemand/") || path.startsWith("/hls/")
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        // The playlist and its segments need the cookies the page set, and the player drops them on
        // the sub-requests it makes itself
        val original = chain.request()
        val request = original.newBuilder().apply {
            val cookies = cookie()
            if (cookies.isNotEmpty()) header("Cookie", cookies)
            if (original.header("Referer") == null) header("Referer", referer())
        }.build()

        val path = request.url.encodedPath
        if (request.method != "GET" ||
            !enabled() ||
            path.endsWith(".m3u8") ||
            path.endsWith(".mpd") ||
            path.endsWith(".key")
        ) {
            return chain.proceed(request)
        }

        return accelerated(request) ?: chain.proceed(request)
    }

    private fun accelerated(request: Request): Response? {
        val range = request.header("Range")?.let(::parseRange)
        val start = range?.first ?: 0L

        val first = try {
            chunkClient.newCall(request.chunk(start, start + CHUNK)).execute()
        } catch (_: Exception) {
            return null
        }

        val head = try {
            if (first.code != 206) return null
            // A server that ignores Range answers 200 with the whole file
            val contentRange = first.header("Content-Range") ?: return null
            val total = contentRange.substringAfter('/', "").toLongOrNull() ?: return null
            Head(total, first.header("Content-Type"), first.body.bytes())
        } catch (_: Exception) {
            return null
        } finally {
            first.close()
        }

        if (head.bytes.isEmpty()) return null
        val endExclusive = minOf(range?.second?.plus(1) ?: head.total, head.total)
        val length = endExclusive - start
        // Short resources (keys, small clips) gain nothing and are cheaper to pass through
        if (length <= head.bytes.size || length < MIN_LENGTH) return null

        val source = ParallelSource(
            pool = pool,
            buffered = head.bytes,
            nextOffset = start + head.bytes.size,
            endExclusive = endExclusive,
            fetch = { from, to -> fetchChunk(request, from, to) },
        )
        val rangeRequested = range != null

        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(if (rangeRequested) 206 else 200)
            .message(if (rangeRequested) "Partial Content" else "OK")
            .apply {
                head.contentType?.let { header("Content-Type", it) }
                if (rangeRequested) header("Content-Range", "bytes $start-${endExclusive - 1}/${head.total}")
                header("Content-Length", length.toString())
                header("Accept-Ranges", "bytes")
            }
            .body(StreamingBody(head.contentType?.toMediaTypeOrNull(), length, source))
            .build()
    }

    private fun fetchChunk(request: Request, start: Long, end: Long): ByteArray {
        chunkClient.newCall(request.chunk(start, end)).execute().use { response ->
            if (response.code != 206) throw IOException("Range $start-${end - 1} answered ${response.code}")
            val bytes = response.body.bytes()
            if (bytes.isEmpty()) throw IOException("Empty range at $start")
            return bytes
        }
    }

    private fun Request.chunk(start: Long, end: Long) = newBuilder()
        .header("Range", "bytes=$start-${end - 1}")
        .header("Accept-Encoding", "identity")
        .build()

    private fun parseRange(value: String): Pair<Long, Long?>? {
        if (!value.startsWith("bytes=")) return null
        val spec = value.removePrefix("bytes=").substringBefore(',').trim()
        val start = spec.substringBefore('-').toLongOrNull() ?: return null
        val end = spec.substringAfter('-', "").toLongOrNull()
        if (start < 0 || (end != null && end < start)) return null
        return start to end
    }

    private class Head(val total: Long, val contentType: String?, val bytes: ByteArray)

    /** Serves the requested bytes in order while the next chunks download in parallel. */
    private class ParallelSource(
        private val pool: ExecutorService,
        private var buffered: ByteArray?,
        private var nextOffset: Long,
        private val endExclusive: Long,
        private val fetch: (Long, Long) -> ByteArray,
    ) : Source {

        private val inFlight = ArrayDeque<Future<ByteArray>>()
        private var position = 0
        private var closed = false

        init {
            fill()
        }

        private fun fill() {
            while (inFlight.size < CONNECTIONS && nextOffset < endExclusive) {
                val from = nextOffset
                val to = minOf(endExclusive, from + CHUNK)
                inFlight.addLast(pool.submit(Callable { fetch(from, to) }))
                nextOffset = to
            }
        }

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (closed) return -1
            while (true) {
                val current = buffered
                if (current != null) {
                    if (position < current.size) {
                        val count = minOf(byteCount, (current.size - position).toLong()).toInt()
                        sink.write(current, position, count)
                        position += count
                        return count.toLong()
                    }
                    buffered = null
                    position = 0
                }

                val next = inFlight.removeFirstOrNull() ?: return -1
                fill()
                buffered = try {
                    next.get()
                } catch (e: Exception) {
                    throw IOException("Chunk download failed", e)
                }
            }
        }

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() {
            closed = true
            buffered = null
            inFlight.forEach { it.cancel(true) }
            inFlight.clear()
        }
    }

    private class StreamingBody(
        private val mediaType: MediaType?,
        private val length: Long,
        private val source: Source,
    ) : ResponseBody() {
        override fun contentType(): MediaType? = mediaType

        override fun contentLength(): Long = length

        override fun source(): BufferedSource = source.buffer()
    }

    private companion object {
        const val CONNECTIONS = 8
        const val CHUNK = 256L * 1024
        const val MIN_LENGTH = 128L * 1024
        const val CHUNK_TIMEOUT_SECONDS = 45L
    }
}
