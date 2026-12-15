package eu.kanade.tachiyomi.animeextension.bn.cineplexbd

import keiyoushi.source.stream.StreamInterceptor
import okhttp3.Call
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
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit

/** Cookies and Referer of the page that produced a stream. */
internal data class StreamCredentials(val cookies: String, val referer: String)

/** Bucket a stream belongs to: its own page's credentials, not the last resolved video's. */
internal fun streamKey(url: HttpUrl): String {
    val segments = url.pathSegments
    return when {
        segments.firstOrNull() == "ondemand" && segments.size >= 2 -> "${url.host}/ondemand/${segments[1]}"
        segments.size >= 2 -> "${url.host}/${segments[0]}"
        else -> url.host
    }
}

/**
 * Cineplex serves every media connection at roughly 2.3 Mbit/s, which is below the bitrate of its 1080p
 * sources, so a single connection can never fill the player buffer. Fetching the same bytes as parallel
 * ranges and serving them in order lifts the stream to the aggregate of the connections.
 */
internal class CineplexStream(
    client: OkHttpClient,
    private val credentials: (HttpUrl) -> StreamCredentials?,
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
        return path.startsWith("/v/") ||
            path.startsWith("/ondemand/") ||
            path.startsWith("/hls/") ||
            path.contains("/Data/")
    }

    override fun intercept(chain: Interceptor.Chain): Response {
        // The playlist and its segments need the cookies the page set, and the player drops them on
        // the sub-requests it makes itself
        val original = chain.request()
        val streamCredentials = credentials(original.url)
        val request = original.newBuilder().apply {
            if (streamCredentials != null) {
                if (streamCredentials.cookies.isNotEmpty()) header("Cookie", streamCredentials.cookies)
                if (original.header("Referer") == null) header("Referer", streamCredentials.referer)
            }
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
        val rangeHeader = request.header("Range")
        val range = rangeHeader?.let(::parseRange)
        // Suffix and multipart ranges are answered correctly by the server; do not rewrite them
        if (rangeHeader != null && range == null) return null
        val start = range?.first ?: 0L

        val probe = try {
            probe(request, start)
        } catch (_: Exception) {
            return null
        }
        val tracker = probe.tracker

        val total = probe.total
        val rangeEnd = range?.last ?: Long.MAX_VALUE
        val endExclusive = minOf(if (rangeEnd == Long.MAX_VALUE) total else rangeEnd + 1, total)
        if (endExclusive <= start) {
            tracker.cancel()
            return null
        }

        val firstEnd = minOf(start + CHUNK, endExclusive)
        // A 206 may cover less than asked; fetch the rest so the stream has no gaps
        val firstBytes = if (probe.bytes.size.toLong() < firstEnd - start) {
            try {
                fetchRange(request, start, firstEnd, tracker)
            } catch (_: Exception) {
                tracker.cancel()
                return null
            }
        } else {
            probe.bytes
        }

        val length = endExclusive - start
        // Short resources (keys, small clips) gain nothing and are cheaper to pass through
        if (firstBytes.isEmpty() || length <= firstBytes.size || length < MIN_LENGTH) {
            tracker.cancel()
            return null
        }

        val source = ParallelSource(
            pool = pool,
            tracker = tracker,
            buffered = firstBytes,
            nextOffset = start + firstBytes.size,
            endExclusive = endExclusive,
            fetch = { from, to -> fetchRange(request, from, to, tracker) },
        )
        val rangeRequested = range != null

        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(if (rangeRequested) 206 else 200)
            .message(if (rangeRequested) "Partial Content" else "OK")
            .apply {
                probe.contentType?.let { header("Content-Type", it) }
                if (rangeRequested) header("Content-Range", "bytes $start-${endExclusive - 1}/$total")
                header("Content-Length", length.toString())
                header("Accept-Ranges", "bytes")
            }
            .body(StreamingBody(probe.contentType?.toMediaTypeOrNull(), length, source))
            .build()
    }

    private fun probe(request: Request, start: Long): Probe {
        val tracker = CallTracker()
        val call = chunkClient.newCall(request.chunk(start, start + CHUNK))
        tracker.add(call)
        try {
            call.execute().use { response ->
                if (response.code != 206) throw IOException("Range $start answered ${response.code}")
                val contentRange = parseContentRange(response.header("Content-Range"))
                    ?: throw IOException("No usable Content-Range at $start")
                if (contentRange.first != start) {
                    throw IOException("Content-Range starts at ${contentRange.first}, wanted $start")
                }
                return Probe(contentRange.third, response.header("Content-Type"), response.body.bytes(), tracker)
            }
        } finally {
            tracker.remove(call)
        }
    }

    /** Reads exactly [start] until [endExclusive], in order, retrying partial or failed answers. */
    private fun fetchRange(request: Request, start: Long, endExclusive: Long, tracker: CallTracker): ByteArray {
        val out = ByteArrayOutputStream((endExclusive - start).coerceAtMost(CHUNK).toInt())
        var position = start
        var attempts = 0
        while (position < endExclusive) {
            val call = chunkClient.newCall(request.chunk(position, endExclusive))
            tracker.add(call)
            var failure: IOException? = null
            var bytes: ByteArray? = null
            try {
                call.execute().use { response ->
                    if (response.code != 206) throw IOException("Range $position answered ${response.code}")
                    val contentRange = parseContentRange(response.header("Content-Range"))
                        ?: throw IOException("No usable Content-Range at $position")
                    if (contentRange.first != position) {
                        throw IOException("Content-Range starts at ${contentRange.first}, wanted $position")
                    }
                    bytes = response.body.bytes()
                }
            } catch (e: IOException) {
                failure = e
            } finally {
                tracker.remove(call)
            }

            val chunk = bytes
            if (chunk == null || chunk.isEmpty()) {
                if (++attempts > MAX_ATTEMPTS) throw failure ?: IOException("Empty range at $position")
                continue
            }
            val take = minOf(chunk.size.toLong(), endExclusive - position).toInt()
            out.write(chunk, 0, take)
            position += take
            attempts = 0
        }
        return out.toByteArray()
    }

    private fun Request.chunk(start: Long, end: Long) = newBuilder()
        .header("Range", "bytes=$start-${end - 1}")
        .header("Accept-Encoding", "identity")
        .build()

    /** Accepts `bytes=start-` and `bytes=start-end`; suffix and multipart forms go to the server. */
    private fun parseRange(value: String): LongRange? {
        if (!value.startsWith("bytes=")) return null
        val spec = value.removePrefix("bytes=").trim()
        if (spec.isEmpty() || spec.contains(',')) return null
        val start = spec.substringBefore('-').toLongOrNull() ?: return null
        val endPart = spec.substringAfter('-', "").trim()
        val end = if (endPart.isEmpty()) Long.MAX_VALUE else endPart.toLongOrNull() ?: return null
        if (start < 0 || end < start) return null
        return start..end
    }

    private fun parseContentRange(value: String?): Triple<Long, Long, Long>? {
        if (value == null || !value.startsWith("bytes ")) return null
        val spec = value.removePrefix("bytes ")
        val total = spec.substringAfter('/', "").toLongOrNull() ?: return null
        val bounds = spec.substringBefore('/')
        val start = bounds.substringBefore('-').toLongOrNull() ?: return null
        val end = bounds.substringAfter('-', "").toLongOrNull() ?: return null
        if (start < 0 || end < start || end >= total) return null
        return Triple(start, end, total)
    }

    private class Probe(
        val total: Long,
        val contentType: String?,
        val bytes: ByteArray,
        val tracker: CallTracker,
    )

    /** Tracks the calls of one response so closing it aborts blocked reads instead of waiting them out. */
    private class CallTracker {
        private val calls = Collections.newSetFromMap(ConcurrentHashMap<Call, Boolean>())

        fun add(call: Call) {
            calls.add(call)
        }

        fun remove(call: Call) {
            calls.remove(call)
        }

        fun cancel() {
            calls.forEach { it.cancel() }
            calls.clear()
        }
    }

    /** Serves the requested bytes in order while the next chunks download in parallel. */
    private class ParallelSource(
        private val pool: ExecutorService,
        private val tracker: CallTracker,
        private var buffered: ByteArray?,
        private var nextOffset: Long,
        private val endExclusive: Long,
        private val fetch: (Long, Long) -> ByteArray,
    ) : Source {

        private val lock = Any()
        private val inFlight = ArrayDeque<Future<ByteArray>>()
        private var pending: Future<ByteArray>? = null
        private var position = 0
        private var closed = false

        init {
            fill()
        }

        private fun fill() {
            synchronized(lock) {
                while (!closed && inFlight.size < CONNECTIONS && nextOffset < endExclusive) {
                    val from = nextOffset
                    val to = minOf(endExclusive, from + CHUNK)
                    inFlight.addLast(pool.submit(Callable { fetch(from, to) }))
                    nextOffset = to
                }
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

                val next = synchronized(lock) { inFlight.removeFirstOrNull() } ?: return -1
                fill()
                pending = next
                buffered = try {
                    next.get()
                } catch (e: Exception) {
                    throw IOException("Chunk download failed", e)
                } finally {
                    pending = null
                }
            }
        }

        override fun timeout(): Timeout = Timeout.NONE

        override fun close() {
            val pending = synchronized(lock) {
                closed = true
                buffered = null
                val waited = this.pending
                val queued = inFlight.toList()
                inFlight.clear()
                queued to waited
            }
            // Cancelling the calls unblocks the workers; interrupting the futures alone does not
            tracker.cancel()
            pending.second?.cancel(true)
            pending.first.forEach { it.cancel(true) }
        }
    }

    private class StreamingBody(
        private val mediaType: MediaType?,
        private val length: Long,
        upstream: Source,
    ) : ResponseBody() {
        // One buffered source for every call: a peek must not consume bytes the body then loses
        private val buffered by lazy(LazyThreadSafetyMode.SYNCHRONIZED) { upstream.buffer() }

        override fun contentType(): MediaType? = mediaType

        override fun contentLength(): Long = length

        override fun source(): BufferedSource = buffered
    }

    private companion object {
        const val CONNECTIONS = 8
        const val CHUNK = 256L * 1024
        const val MIN_LENGTH = 128L * 1024
        const val MAX_ATTEMPTS = 2
        const val CHUNK_TIMEOUT_SECONDS = 45L
    }
}
