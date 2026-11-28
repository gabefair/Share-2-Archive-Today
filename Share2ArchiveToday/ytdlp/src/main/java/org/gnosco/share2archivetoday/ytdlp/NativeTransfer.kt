package org.gnosco.share2archivetoday.ytdlp

import android.content.Context
import android.net.http.HttpEngine
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * Downloads the streams yt-dlp resolved, using the platform's Cronet stack (HttpEngine:
 * HTTP/2, HTTP/3, connection reuse) instead of Python's urllib.
 *
 * Handles progressive https (parallel Range chunks), HLS media playlists (AES-128 via
 * javax.crypto, EXT-X-MAP, byte ranges) and DASH fragment lists. Chunks are streamed to
 * their offset in the .part file and segments to their own files, so an interrupted
 * download resumes where it stopped. A missing segment or short read fails the stream: an
 * archive must not contain silent gaps.
 *
 * Every stream comes back with the SHA-256 of the bytes as received (before any remux) and
 * the origin's response facts, which the archive manifest records for chain of custody.
 */
class NativeTransfer(
    context: Context,
    private val cancelled: () -> Boolean,
    private val onProgress: (downloaded: Long, total: Long) -> Unit,
) {

    /** What arrived from the origin, before anything on the device rewrote it. */
    data class Received(val file: File, val sha256: String, val response: ResponseFacts?)

    private val http = Http(context)

    /** Downloads [plan] to [dest] (in the per-download scratch directory) and returns it. */
    fun download(plan: StreamPlan, dest: File): File = fetch(plan, dest).file

    fun fetch(plan: StreamPlan, dest: File): Received {
        if (!plan.native) throw NativeUnsupportedException("${plan.protocol} needs yt-dlp's downloader")
        dest.parentFile?.mkdirs()
        val factsFile = File(dest.path + FACTS_SUFFIX)
        if (dest.isFile && dest.length() > 0) {
            // Finished on an earlier attempt.
            return Received(dest, Hashing.sha256(dest), ResponseFacts.load(factsFile))
        }
        val facts = AtomicReference<ResponseFacts?>(null)
        val sha = when (plan.protocol) {
            "https", "http" -> downloadProgressive(plan, dest, facts)
            "m3u8_native" -> downloadHls(plan, dest, facts)
            "http_dash_segments" -> downloadSegments(plan, dest, dashSegments(plan), init = null, facts = facts)
            else -> throw NativeUnsupportedException("Unsupported protocol ${plan.protocol}")
        }
        facts.get()?.save(factsFile)
        return Received(dest, sha, facts.get())
    }

    // region progressive

    private fun downloadProgressive(plan: StreamPlan, dest: File, facts: AtomicReference<ResponseFacts?>): String {
        val part = File(dest.path + ".part")
        val stateFile = File(dest.path + ".state")
        val headers = plan.requestHeaders()
        // Saved chunk marks are only trustworthy while the .part file they describe exists
        // and the server still reports the same size (same resource after a re-resolve).
        val saved = ChunkState.load(stateFile)
            ?.takeIf { part.isFile && (plan.filesize == null || it.total == plan.filesize) }
        val state = saved
            ?: ChunkState.create(probeLength(plan.url, headers, plan.filesize, facts), plan.httpChunkSize)
                .also { part.delete() }

        if (state.total <= 0) {
            // No length and no range support: one sequential request, restarted each attempt.
            val sha = streamWhole(plan.url, headers, part, facts)
            finish(part, dest, stateFile, expected = null)
            return sha
        }
        state.save(stateFile)

        RandomAccessFile(part, "rw").use { raf ->
            if (raf.length() != state.total) raf.setLength(state.total)
            val channel = raf.channel
            val done = AtomicLong(state.completedBytes())
            onProgress(done.get(), state.total)
            runParallel(state.pendingChunks()) { index ->
                fetchChunk(plan.url, headers, state.range(index), channel, done, state.total, facts)
                synchronized(state) {
                    state.markDone(index)
                    state.save(stateFile)
                }
            }
            channel.force(false)
        }
        finish(part, dest, stateFile, expected = state.total)
        // Chunks land out of order, so the digest is taken in one sequential pass at the end.
        return Hashing.sha256(dest)
    }

    /**
     * Streams one Range chunk to its offset. A retry asks only for the bytes still missing,
     * so a dropped connection near the end of a 10 MiB chunk does not refetch all of it.
     */
    private fun fetchChunk(
        url: String,
        headers: Map<String, String>,
        range: ByteRangeSpec,
        channel: FileChannel,
        done: AtomicLong,
        total: Long,
        facts: AtomicReference<ResponseFacts?>,
    ) {
        var written = 0L
        withRetries {
            val remaining = ByteRangeSpec(range.offset + written, range.length - written)
            http.open(url, headers, remaining.header()).useResponse { conn ->
                val code = conn.responseCode
                if (code == HttpURLConnection.HTTP_OK) {
                    // A server that ignores Range would hand every worker the whole file.
                    throw NativeUnsupportedException("Server ignored the Range header")
                }
                if (code !in 200..299) throw http.statusError(code, url)
                facts.compareAndSet(null, ResponseFacts.from(conn))
                val buf = ByteArray(BUFFER)
                conn.inputStream.use { input ->
                    while (written < range.length) {
                        if (cancelled()) throw TransferCancelled()
                        val want = minOf(buf.size.toLong(), range.length - written).toInt()
                        val n = input.read(buf, 0, want)
                        if (n < 0) break
                        channel.write(ByteBuffer.wrap(buf, 0, n), range.offset + written)
                        written += n
                        onProgress(done.addAndGet(n.toLong()), total)
                    }
                }
                if (written != range.length) {
                    throw ShortReadException("Chunk at ${range.offset} ended after $written of ${range.length} bytes")
                }
            }
        }
    }

    /** Learns the size from a one-byte range request; 0 means "unknown, no ranges". */
    private fun probeLength(
        url: String,
        headers: Map<String, String>,
        hint: Long?,
        facts: AtomicReference<ResponseFacts?>,
    ): Long = withRetries {
        http.open(url, headers, "bytes=0-0").useResponse { conn ->
            when (conn.responseCode) {
                HttpURLConnection.HTTP_PARTIAL -> {
                    facts.compareAndSet(null, ResponseFacts.from(conn))
                    conn.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                        ?: hint ?: 0L
                }
                // The server ignored Range; parallel chunks would each get the whole file.
                HttpURLConnection.HTTP_OK -> 0L
                else -> throw http.statusError(conn.responseCode, url)
            }
        }
    }

    private fun streamWhole(
        url: String,
        headers: Map<String, String>,
        part: File,
        facts: AtomicReference<ResponseFacts?>,
    ): String = withRetries {
        http.open(url, headers, null).useResponse { conn ->
            if (conn.responseCode !in 200..299) throw http.statusError(conn.responseCode, url)
            facts.set(ResponseFacts.from(conn))
            val total = conn.contentLengthLong
            val digest = MessageDigest.getInstance("SHA-256")
            DigestOutputStream(part.outputStream().buffered(BUFFER), digest).use { out ->
                copy(conn.inputStream, out, total)
            }
            if (total > 0 && part.length() != total) {
                throw IncompleteTransferException("Short read: ${part.length()} of $total bytes")
            }
            digest.digest().toHex()
        }
    }

    // endregion

    // region segmented (HLS / DASH)

    private data class Segment(
        val url: String,
        val range: ByteRangeSpec?,
        val key: HlsKey?,
        val sequence: Long,
    )

    private fun downloadHls(plan: StreamPlan, dest: File, facts: AtomicReference<ResponseFacts?>): String {
        val (body, playlistFacts) = withRetries { http.fetchWithFacts(plan.url, plan.requestHeaders(), null, cancelled) }
        facts.set(playlistFacts)
        val playlist = HlsPlaylist.parse(String(body), plan.url)
        when {
            playlist.isMaster -> throw NativeUnsupportedException("HLS master playlist")
            !playlist.endList -> throw NativeUnsupportedException("Live HLS")
            playlist.segments.isEmpty() -> throw IncompleteTransferException("HLS playlist has no segments")
            playlist.segments.any { it.key != null && it.key.method != "AES-128" } ->
                throw NativeUnsupportedException("HLS ${playlist.segments.first { it.key != null }.key?.method}")
            playlist.segments.map { it.init }.distinct().size > 1 ->
                throw NativeUnsupportedException("HLS init section changes mid-stream")
        }
        val segments = playlist.segments.map { Segment(it.uri, it.byteRange, it.key, it.sequence) }
        return downloadSegments(plan, dest, segments, playlist.segments.first().init, facts)
    }

    private fun dashSegments(plan: StreamPlan): List<Segment> =
        plan.fragments.mapIndexed { i, f ->
            val url = f.url ?: HlsPlaylist.resolve(
                plan.fragmentBaseUrl ?: plan.url,
                f.path ?: throw IncompleteTransferException("Fragment $i has no URL"),
            )
            Segment(url, f.range?.let(::parseRange), key = null, sequence = i.toLong())
        }

    private fun downloadSegments(
        plan: StreamPlan,
        dest: File,
        segments: List<Segment>,
        init: HlsInit?,
        facts: AtomicReference<ResponseFacts?>,
    ): String {
        val dir = File(dest.path + ".segs").apply { mkdirs() }
        val headers = plan.requestHeaders()
        val keys = ConcurrentHashMap<String, ByteArray>()
        fun segFile(i: Int) = File(dir, "%06d.bin".format(i))

        val initFile = File(dir, "init.bin")
        if (init != null && !initFile.isFile) {
            val bytes = withRetries { http.fetch(init.uri, headers, init.byteRange?.header(), cancelled) }
            writeAtomically(initFile, bytes)
        }

        val done = AtomicLong(segments.indices.sumOf { if (segFile(it).isFile) segFile(it).length() else 0L })
        val completed = AtomicLong(segments.indices.count { segFile(it).isFile }.toLong())
        fun estimate(): Long {
            val n = completed.get()
            if (n == 0L) return plan.filesize ?: 0L
            return plan.filesize ?: (done.get() / n * segments.size)
        }
        onProgress(done.get(), estimate())

        val pending = segments.indices.filter { !segFile(it).isFile }
        runParallel(pending) { i ->
            val seg = segments[i]
            val (raw, segFacts) = try {
                withRetries { http.fetchWithFacts(seg.url, headers, seg.range?.header(), cancelled) }
            } catch (e: HttpStatusException) {
                throw IncompleteTransferException("Fragment ${i + 1} unavailable (HTTP ${e.status})")
            }
            facts.compareAndSet(null, segFacts)
            if (seg.range != null && raw.size.toLong() != seg.range.length) {
                throw IncompleteTransferException("Fragment ${i + 1} incomplete")
            }
            if (raw.isEmpty()) throw IncompleteTransferException("Fragment ${i + 1} unavailable (empty)")
            val bytes = seg.key?.let { decrypt(raw, it, seg.sequence, headers, keys) } ?: raw
            writeAtomically(segFile(i), bytes)
            completed.incrementAndGet()
            onProgress(done.addAndGet(bytes.size.toLong()), estimate())
        }

        val part = File(dest.path + ".part")
        val digest = MessageDigest.getInstance("SHA-256")
        DigestOutputStream(part.outputStream().buffered(BUFFER), digest).use { out ->
            if (init != null) initFile.inputStream().use { it.copyTo(out, BUFFER) }
            for (i in segments.indices) {
                if (cancelled()) throw TransferCancelled()
                val f = segFile(i)
                if (!f.isFile) throw IncompleteTransferException("Fragment ${i + 1} unavailable")
                f.inputStream().use { it.copyTo(out, BUFFER) }
            }
        }
        finish(part, dest, stateFile = null, expected = null)
        dir.deleteRecursively()
        return digest.digest().toHex()
    }

    private fun decrypt(
        data: ByteArray,
        key: HlsKey,
        sequence: Long,
        headers: Map<String, String>,
        cache: ConcurrentHashMap<String, ByteArray>,
    ): ByteArray {
        val uri = key.uri ?: throw NativeUnsupportedException("AES-128 key without URI")
        // getOrPut is not atomic; parallel segments of one key would each fetch it.
        val keyBytes = cache[uri] ?: synchronized(cache) {
            cache[uri] ?: withRetries { http.fetch(uri, headers, null, cancelled) }.also { cache[uri] = it }
        }
        if (keyBytes.size != 16) throw IncompleteTransferException("HLS key has ${keyBytes.size} bytes")
        val iv = key.iv ?: HlsPlaylist.sequenceIv(sequence)
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), IvParameterSpec(iv))
        return cipher.doFinal(data)
    }

    private fun parseRange(raw: String): ByteRangeSpec {
        val start = raw.substringBefore('-').trim().toLong()
        val end = raw.substringAfter('-').trim().toLong()
        return ByteRangeSpec(start, end - start + 1)
    }

    // endregion

    // region helpers

    private fun finish(part: File, dest: File, stateFile: File?, expected: Long?): File {
        if (expected != null && part.length() != expected) {
            throw IncompleteTransferException("Expected $expected bytes, have ${part.length()}")
        }
        if (dest.exists()) dest.delete()
        if (!part.renameTo(dest)) throw IOException("Could not finalize ${dest.name}")
        stateFile?.delete()
        return dest
    }

    private fun writeAtomically(target: File, bytes: ByteArray) {
        val tmp = File(target.path + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) throw IOException("Could not write ${target.name}")
    }

    /** Runs [work] for every item with [PARALLELISM] workers; the first failure aborts the rest. */
    private fun <T> runParallel(items: List<T>, work: (T) -> Unit) {
        if (items.isEmpty()) return
        val pool = Executors.newFixedThreadPool(minOf(PARALLELISM, items.size))
        try {
            val futures: List<Future<*>> = items.map { item ->
                pool.submit {
                    if (cancelled()) throw TransferCancelled()
                    work(item)
                }
            }
            for (f in futures) {
                try {
                    f.get()
                } catch (e: ExecutionException) {
                    throw e.cause ?: e
                }
            }
        } finally {
            pool.shutdownNow()
        }
    }

    /** Transient network errors and 5xx/429 are retried; expiry and 4xx are not. */
    private fun <T> withRetries(block: () -> T): T {
        var delayMs = 1_000L
        var attempt = 0
        while (true) {
            if (cancelled()) throw TransferCancelled()
            try {
                return block()
            } catch (e: IOException) {
                val retryable = when (e) {
                    is TransferCancelled, is UrlExpiredException, is IncompleteTransferException,
                    is NativeUnsupportedException -> false
                    is HttpStatusException -> e.status == 429 || e.status >= 500
                    else -> true
                }
                attempt++
                if (!retryable || attempt >= MAX_ATTEMPTS) throw e
                Thread.sleep(delayMs)
                delayMs *= 2
            }
        }
    }

    private fun copy(input: InputStream, out: OutputStream, total: Long) {
        val buf = ByteArray(BUFFER)
        var sum = 0L
        input.use {
            while (true) {
                if (cancelled()) throw TransferCancelled()
                val n = it.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                sum += n
                onProgress(sum, total)
            }
        }
    }

    // endregion

    /** Thin blocking client over the platform Cronet stack. One engine per process. */
    private class Http(context: Context) {
        private val engine: HttpEngine = SharedHttpEngine.get(context)

        fun open(url: String, headers: Map<String, String>, range: String?): HttpURLConnection {
            val conn = engine.openConnection(URL(url)) as HttpURLConnection
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.instanceFollowRedirects = true
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            if (range != null) conn.setRequestProperty("Range", range)
            return conn
        }

        fun fetch(url: String, headers: Map<String, String>, range: String?, cancelled: () -> Boolean): ByteArray =
            fetchWithFacts(url, headers, range, cancelled).first

        fun fetchWithFacts(
            url: String,
            headers: Map<String, String>,
            range: String?,
            cancelled: () -> Boolean,
        ): Pair<ByteArray, ResponseFacts> =
            open(url, headers, range).useResponse { conn ->
                val code = conn.responseCode
                if (range != null && code == HttpURLConnection.HTTP_OK) {
                    // A server that ignores Range would hand every worker the whole file.
                    throw NativeUnsupportedException("Server ignored the Range header")
                }
                if (code !in 200..299) throw statusError(code, url)
                val facts = ResponseFacts.from(conn)
                val out = java.io.ByteArrayOutputStream(maxOf(conn.contentLength, BUFFER))
                val buf = ByteArray(BUFFER)
                conn.inputStream.use { input ->
                    while (true) {
                        if (cancelled()) throw TransferCancelled()
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                    }
                }
                out.toByteArray() to facts
            }

        fun statusError(code: Int, url: String): IOException =
            if (code == 403 || code == 410) UrlExpiredException(code, url) else HttpStatusException(code, url)
    }

    companion object {
        private const val PARALLELISM = 4
        private const val MAX_ATTEMPTS = 4
        private const val BUFFER = 256 * 1024
        private const val TIMEOUT_MS = 30_000
        private const val FACTS_SUFFIX = ".response.json"
    }
}

/**
 * The origin's own account of a stream: final URL after redirects and the response headers
 * that date and identify the bytes (Date, Last-Modified, ETag, length, type, server).
 */
data class ResponseFacts(val finalUrl: String?, val status: Int, val headers: Map<String, String>) {

    fun toJson(): JSONObject = JSONObject().apply {
        put("final_url", finalUrl ?: JSONObject.NULL)
        put("status", status)
        put("headers", JSONObject(headers.toSortedMap()))
    }

    fun save(file: File) = runCatching { file.writeText(toJson().toString()) }

    companion object {
        /** Headers worth keeping; cookies and anything request-specific are left out. */
        val RECORDED = listOf(
            "Date", "Last-Modified", "ETag", "Content-Type", "Content-Length", "Content-Range",
            "Server", "Age", "Expires", "Cache-Control", "Via", "X-Cache", "Content-MD5",
            "Digest", "X-Goog-Hash", "Accept-Ranges", "Alt-Svc",
        )

        fun from(conn: HttpURLConnection): ResponseFacts = ResponseFacts(
            finalUrl = conn.url?.toString(),
            status = conn.responseCode,
            headers = RECORDED.mapNotNull { name -> conn.getHeaderField(name)?.let { name to it } }.toMap(),
        )

        fun parse(o: JSONObject): ResponseFacts {
            val h = o.optJSONObject("headers") ?: JSONObject()
            return ResponseFacts(
                finalUrl = if (o.isNull("final_url")) null else o.optString("final_url"),
                status = o.optInt("status"),
                headers = buildMap { for (k in h.keys()) put(k, h.getString(k)) },
            )
        }

        fun load(file: File): ResponseFacts? =
            if (file.isFile) runCatching { parse(JSONObject(file.readText())) }.getOrNull() else null
    }
}

/** One Cronet engine per process, shared by media transfers and yt-dlp's own requests. */
object SharedHttpEngine {
    @Volatile private var shared: HttpEngine? = null

    fun get(context: Context): HttpEngine =
        shared ?: synchronized(this) {
            shared ?: HttpEngine.Builder(context.applicationContext)
                .setEnableHttp2(true)
                .setEnableQuic(true)
                .setEnableBrotli(true)
                .build()
                .also { shared = it }
        }
}

object Hashing {
    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

/** Resume bookkeeping for parallel Range chunks, persisted next to the .part file. */
internal class ChunkState(val total: Long, val chunkSize: Long, private val done: MutableSet<Int>) {
    val count: Int get() = ((total + chunkSize - 1) / chunkSize).toInt()

    fun range(index: Int): ByteRangeSpec {
        val start = index * chunkSize
        return ByteRangeSpec(start, minOf(chunkSize, total - start))
    }

    fun pendingChunks(): List<Int> = (0 until count).filter { it !in done }
    fun completedBytes(): Long = done.sumOf { range(it).length }
    fun markDone(index: Int) { done += index }

    fun toJson(): String = JSONObject()
        .put("total", total)
        .put("chunk", chunkSize)
        .put("done", JSONArray(done.sorted()))
        .toString()

    fun save(file: File) = file.writeText(toJson())

    companion object {
        const val DEFAULT_CHUNK = 8L * 1024 * 1024
        const val MIN_CHUNK = 1L * 1024 * 1024
        const val MAX_CHUNK = 16L * 1024 * 1024

        /** @param chunkHint yt-dlp's `http_chunk_size` (YouTube asks for 10 MiB to avoid throttling). */
        fun create(total: Long, chunkHint: Long?): ChunkState =
            ChunkState(total, (chunkHint ?: DEFAULT_CHUNK).coerceIn(MIN_CHUNK, MAX_CHUNK), mutableSetOf())

        fun parse(json: String): ChunkState? = runCatching {
            val o = JSONObject(json)
            val arr = o.getJSONArray("done")
            ChunkState(o.getLong("total"), o.getLong("chunk"), (0 until arr.length()).mapTo(mutableSetOf()) { arr.getInt(it) })
        }.getOrNull()

        fun load(file: File): ChunkState? = if (file.isFile) parse(file.readText()) else null
    }
}

private inline fun <T> HttpURLConnection.useResponse(block: (HttpURLConnection) -> T): T =
    try {
        block(this)
    } finally {
        disconnect()
    }
