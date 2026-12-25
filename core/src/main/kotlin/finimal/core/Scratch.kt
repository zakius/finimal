package finimal.core

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption
import java.util.BitSet
import kotlin.concurrent.thread
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** The server refused the request. Only a 5xx, or a 401 from a stale token, is worth retrying. */
class HttpStatus(val code: Int) : IOException("HTTP $code")

/** The server sent a file of a different size than it lists, such as a captive portal page or a file replaced mid-download. */
class WrongFile(message: String) : IOException(message)

/** A chunk could not be written because the disk is full or gone. */
class StorageError(cause: IOException) : IOException(cause.message, cause)

private const val TRASH_PREFIX = ".deleting-"

/** How long fetched bytes may wait in memory before they go to the part, where readers find them. */
private const val FLUSH_NANOS = 5_000_000L

/** The first [bytes] of [chunk], left in its part by a broken connection. [version] tells which file on the server they came from. */
private class KeptPart(val chunk: Int, val bytes: Long, val version: String)

/**
 * Server files kept on disk in fixed-size chunks. Streaming and downloads share them, so bytes fetched by one are
 * read by the other. Each entry is a folder per file version (its key) holding a `length` file, the whole chunks
 * `0`, `1`, and so on, and `<n>.part` for a chunk being written or synced. A chunk file appears only after all of it
 * is on disk and synced, so a crash leaves at worst three `.part` files, which are fetched again.
 *
 * One filler thread per entry fetches what its open [Demand]s ask for. It hands each whole chunk to a thread that
 * syncs and renames it, and fetches the next one meanwhile. Readers never fetch. They wait for the filler and read the
 * chunk it is writing as the bytes arrive.
 */
class Scratch(val dir: File, private val http: OkHttpClient, val chunkSize: Int = 4 * 1024 * 1024) {
    private val entries = HashMap<String, Entry>()
    @Volatile private var closed = false

    /** Called when a chunk can't be written; returns true when it freed space worth trying again for. */
    @Volatile var onStorageFull: () -> Boolean = { false }

    init {
        thread(name = "scratch-trash", isDaemon = true) {
            for (name in dir.list().orEmpty()) {
                if (name.startsWith(TRASH_PREFIX)) File(dir, name).deleteRecursively()
            }
        }
    }

    @Synchronized
    fun entry(key: String): Entry {
        check(!closed) { "scratch closed" }
        return entries.getOrPut(key) { Entry(key, File(dir, key)) }
    }

    fun keys(): List<String> = dir.list().orEmpty().filter { name ->
        !name.startsWith(TRASH_PREFIX) && File(dir, name).isDirectory
    }

    /** Removes [key]'s bytes and returns true, unless a reader, buffer or download has it open. */
    fun delete(key: String): Boolean {
        val e = synchronized(this) { entries[key] }
        if (e != null && !e.release()) return false
        // Deleting gigabytes takes long and entry() needs the lock, so under it the folder only gets out of the way.
        val trash = File(dir, "$TRASH_PREFIX$key-${System.nanoTime()}")
        synchronized(this) {
            // An entry() since the lookup above may have opened the key.
            if (entries[key] !== e) return false
            entries.remove(key)
            val folder = File(dir, key)
            try {
                folder.moveOver(trash)
            } catch (e: IOException) {
                // The folder doesn't exist, or on Windows a file in it is still open.
                folder.deleteRecursively()
            }
        }
        trash.deleteRecursively()
        return true
    }

    /** Stops every filler and reader but keeps the files. Used when switching storage location. */
    fun close() {
        val all = synchronized(this) {
            closed = true
            entries.values.toList()
        }
        for (entry in all) entry.shutDown()
    }

    enum class Priority { READ, BUFFER, DOWNLOAD }

    /** What an open reader, buffer or download wants on disk: [ahead] bytes from [position], or the rest of the file. */
    inner class Demand internal constructor(
        private val entry: Entry, position: Long, val ahead: Long, val priority: Priority, internal val seq: Long,
    ) : Closeable {
        @Volatile var position = position
            private set

        fun moveTo(pos: Long) {
            val crossed = pos / chunkSize != position / chunkSize
            position = pos
            if (crossed) entry.wake()
        }

        override fun close() = entry.drop(this)
    }

    inner class Entry internal constructor(val key: String, private val folder: File) {
        /** Total bytes; -1 until the server says. */
        var length: Long = run {
            val file = File(folder, "length")
            val saved = if (file.exists()) file.readText().trim().toLongOrNull() else null
            saved ?: -1L
        }
            private set
        private val present = BitSet()
        private var presentCount = 0
        private var writing = -1
        private var written = 0L
        /** The [KeptPart.version] of the bytes being written, or null if they can't be continued by a later request. */
        private var writingVersion: String? = null
        /** Never the chunk in [writing] or [syncing]. Readers don't see it until [fetch] continues it. */
        private var kept: KeptPart? = null
        /** A whole chunk that [store] is syncing; its bytes are still in its part. */
        private var syncing = -1
        private var syncFailure: IOException? = null
        private var url: (() -> String)? = null
        private var expectedSize: Long? = null
        private val demands = ArrayList<Demand>()
        private var seq = 0L
        private var filler: Thread? = null
        private var call: Call? = null
        /** The chunk [call] was made for, -1 when there is none. */
        private var requested = -1
        /** The last failure, until a request works again. */
        private var error: IOException? = null
        /** Failures in a row without any lasting bytes fetched between them; sets how long [backOff] waits. */
        private var failures = 0
        private var fatal = false
        private var lowSpace = false
        private var gone = false
        private var touched = 0L
        private var targetDirty = true
        private var cachedTarget: Int? = null
        private var waiters = 0
        private var waitingReaders = 0

        private fun invalidateTarget() {
            targetDirty = true
        }

        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        private fun notifyWaiters() {
            if (waiters > 0) (this as Object).notifyAll()
        }

        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        private fun awaitSignal(timeoutMs: Long = 0L) {
            waiters++
            try {
                if (timeoutMs > 0L) (this as Object).wait(timeoutMs) else (this as Object).wait()
            } finally {
                waiters--
            }
        }

        init {
            for (f in folder.listFiles().orEmpty()) {
                val i = f.name.toIntOrNull()
                if (i != null) {
                    present.set(i)
                } else if (f.name.endsWith(".part")) {
                    f.delete()
                }
            }
            presentCount = present.cardinality()
        }

        private fun chunks() = ((length + chunkSize - 1) / chunkSize).toInt()
        private fun chunkLength(i: Int) = minOf(chunkSize.toLong(), length - i.toLong() * chunkSize)
        private fun chunkFile(i: Int) = File(folder, "$i")
        private fun partFile(i: Int) = File(folder, "$i.part")

        /** Where the bytes come from; [size] is the length the server lists, checked against what it sends. */
        @Synchronized
        fun source(url: () -> String, size: Long?) {
            this.url = url
            expectedSize = if (size != null && size > 0) size else null
        }

        @get:Synchronized val complete get() = length >= 0 && presentCount == chunks()

        /** Bytes of whole chunks on disk. */
        @Synchronized
        fun bytes(): Long {
            if (length < 0 || presentCount == 0) return 0
            val last = chunks() - 1
            val full = presentCount.toLong() * chunkSize
            return if (present[last]) full - chunkSize + chunkLength(last) else full
        }

        fun touched(): Long = folder.lastModified()

        /** How many bytes from [from] can be read without waiting for the network. */
        @Synchronized
        fun contiguous(from: Long): Long {
            if (length < 0 || from >= length) return 0
            val i = nextMissing((from / chunkSize).toInt())
            var end = i.toLong() * chunkSize
            if (writing == i) end += written
            return (minOf(end, length) - from).coerceAtLeast(0)
        }

        /** The first chunk from [first] on that still has to be fetched. */
        private fun nextMissing(first: Int): Int {
            val i = present.nextClearBit(first)
            return if (i == syncing) present.nextClearBit(i + 1) else i
        }

        @Synchronized
        fun inUse() = demands.isNotEmpty()

        /** Registers a demand and starts the filler. A new demand also clears a failure, so it is tried again. */
        @Synchronized
        fun demand(position: Long, ahead: Long, priority: Priority): Demand {
            check(!gone) { "entry removed" }
            checkNotNull(url) { "no source for $key" }
            val d = Demand(this, position, ahead, priority, seq++)
            demands += d
            error = null
            fatal = false
            lowSpace = false
            syncFailure = null
            invalidateTarget()
            if (filler == null) {
                failures = 0
                filler = thread(name = "fill-$key", isDaemon = true) { fill() }
            }
            wake()
            return d
        }

        internal fun drop(d: Demand) = synchronized(this) {
            demands -= d
            invalidateTarget()
            wake()
        }

        @Synchronized
        internal fun wake() {
            invalidateTarget()
            notifyWaiters()
            val next = target()
            val unwanted = if (writing >= 0) {
                next != writing
            } else {
                // The call still waits for its headers. When nobody wants anything it may go on, because a player often
                // closes a request and asks for the same chunk again a moment later.
                val waiting = requested >= 0 && nextMissing(requested) == requested
                waiting && next != null && next != requested
            }
            if (unwanted) call?.cancel()
        }

        @Synchronized
        internal fun release(): Boolean {
            if (demands.isNotEmpty()) return false
            shutDown()
            return true
        }

        @Synchronized
        internal fun shutDown() {
            gone = true
            demands.clear()
            invalidateTarget()
            call?.cancel()
            notifyWaiters()
        }

        /**
         * Sequential reader that keeps the current completed chunk's [FileChannel] open across reads, avoiding an
         * open/close syscall pair on every 256 KB slice. Incomplete `.part` files are still opened per read so the
         * filler can rename them freely on every OS.
         */
        inner class Reader internal constructor() : Closeable {
            private var openChunk = -1
            private var openChannel: FileChannel? = null

            fun read(pos: Long, buf: ByteArray, off: Int, len: Int, timeoutMs: Long): Int =
                readInternal(pos, buf, off, len, timeoutMs, this)

            internal fun channelFor(chunkIndex: Int, file: File): FileChannel {
                val existing = openChannel
                if (existing != null && openChunk == chunkIndex) return existing
                close()
                return FileChannel.open(file.toPath()).also {
                    openChunk = chunkIndex
                    openChannel = it
                }
            }

            override fun close() {
                openChannel?.let { catching { it.close() } }
                openChannel = null
                openChunk = -1
            }
        }

        fun reader(): Reader = Reader()

        /**
         * Reads up to [len] bytes at [pos], waiting up to [timeoutMs] for the filler. Returns -1 past the end. Throws
         * the filler's failure, or [InterruptedIOException] when its last try failed or nothing came in time.
         */
        fun read(pos: Long, buf: ByteArray, off: Int, len: Int, timeoutMs: Long): Int =
            readInternal(pos, buf, off, len, timeoutMs, null)

        private fun readInternal(pos: Long, buf: ByteArray, off: Int, len: Int, timeoutMs: Long, reader: Reader?): Int {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (true) {
                val i = (pos / chunkSize).toInt()
                val inChunk = pos - i.toLong() * chunkSize
                var isCompleteChunk = false
                val (file, available) = synchronized(this) {
                    while (true) {
                        if (gone) throw InterruptedIOException("closed")
                        if (length in 0..pos) return -1
                        when {
                            length >= 0 && present[i] -> {
                                isCompleteChunk = true
                                return@synchronized chunkFile(i) to chunkLength(i) - inChunk
                            }
                            syncing == i -> return@synchronized partFile(i) to chunkLength(i) - inChunk
                            writing == i && written > inChunk -> return@synchronized partFile(i) to written - inChunk
                            fatal -> throw error!!
                            error != null && writing != i -> throw InterruptedIOException("no data: ${error!!.message}")
                        }
                        val wait = deadline - System.currentTimeMillis()
                        if (wait <= 0) {
                            val lastError = error
                            if (lastError != null) throw InterruptedIOException("no data: ${lastError.message}")
                            throw InterruptedIOException("no data")
                        }
                        waitingReaders++
                        try {
                            awaitSignal(wait)
                        } finally {
                            waitingReaders--
                        }
                    }
                    @Suppress("UNREACHABLE_CODE") error("unreachable")
                }
                // On Windows, only a FileChannel (not a RandomAccessFile) lets the filler rename the part while it is open.
                val count = minOf(len.toLong(), available).toInt()
                val n = try {
                    if (isCompleteChunk && reader != null) {
                        reader.channelFor(i, file).read(ByteBuffer.wrap(buf, off, count), inChunk)
                    } else {
                        FileChannel.open(file.toPath()).use { channel -> channel.read(ByteBuffer.wrap(buf, off, count), inChunk) }
                    }
                } catch (e: IOException) {
                    if (isCompleteChunk && reader != null) reader.close()
                    // Between the check above and this open, the filler may have renamed the part to its chunk, or
                    // deleted it to start over. Windows reports a part being deleted as AccessDenied. Retry until the deadline.
                    val partMoved = e is NoSuchFileException || e is AccessDeniedException
                    if (!partMoved || System.currentTimeMillis() > deadline) throw e
                    continue
                }
                if (n <= 0) continue
                touch()
                return n
            }
        }

        /** Waits up to [timeoutMs] for the length, which the first response tells. */
        fun awaitLength(timeoutMs: Long): Long = synchronized(this) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (length < 0) {
                if (gone) throw InterruptedIOException("closed")
                if (fatal) throw error!!
                val lastError = error
                if (lastError != null) throw InterruptedIOException("no answer: ${lastError.message}")
                val wait = deadline - System.currentTimeMillis()
                if (wait <= 0) throw InterruptedIOException("no answer")
                awaitSignal(wait)
            }
            length
        }

        /**
         * Fills the whole file, reporting bytes on disk and the total length. A fatal failure throws at once. A passing
         * one, such as a network error, throws only after [stallMs] go by without new bytes. Interruptible.
         */
        fun download(stallMs: Long = 60_000, onProgress: (Long, Long) -> Unit = { _, _ -> }) {
            demand(0, Long.MAX_VALUE, Priority.DOWNLOAD).use {
                var lastBytes = -1L
                var mostHeld = -1L
                var lastProgress = System.currentTimeMillis()
                while (true) {
                    val (bytes, held, total) = synchronized(this) {
                        if (complete) return
                        if (gone) throw InterruptedIOException("closed")
                        if (fatal) throw error!!
                        if (lowSpace) throw StorageError(IOException("storage full"))
                        Triple(bytes(), bytes() + maxOf(written, kept?.bytes ?: 0L), length)
                    }
                    val now = System.currentTimeMillis()
                    // On a slow link one chunk can take longer than stallMs. Bytes fetched again after they were lost don't count.
                    if (held > mostHeld) {
                        mostHeld = held
                        lastProgress = now
                    }
                    if (bytes != lastBytes) {
                        lastBytes = bytes
                        onProgress(bytes, total)
                    }
                    synchronized(this) {
                        val lastError = error
                        if (lastError != null && now - lastProgress > stallMs) throw lastError
                        if (!complete) awaitSignal(1_000)
                    }
                }
            }
        }

        private fun touch() {
            val now = System.currentTimeMillis()
            if (now - touched > 60_000) {
                touched = now
                folder.setLastModified(now)
            }
        }

        private fun target(): Int? {
            if (!targetDirty) return cachedTarget
            val result = computeTarget()
            cachedTarget = result
            targetDirty = false
            return result
        }

        private fun computeTarget(): Int? {
            if (gone || fatal) return null
            val eligible = demands.filter { d -> !lowSpace || d.priority == Priority.READ }
            val order = eligible.sortedWith(compareBy<Demand> { d -> d.priority }.thenByDescending { d -> d.seq })
            if (length < 0) {
                val first = order.firstOrNull() ?: return null
                return (first.position / chunkSize).toInt()
            }
            for (d in order) {
                if (d.position >= length) continue
                val first = (d.position / chunkSize).toInt()
                val last = if (d.ahead == Long.MAX_VALUE) {
                    chunks() - 1
                } else {
                    val end = minOf(length, d.position + d.ahead)
                    ((end - 1) / chunkSize).toInt()
                }
                val i = nextMissing(first)
                if (i <= last) return i
            }
            return null
        }

        private fun fill() {
            while (true) {
                val start = synchronized(this) {
                    while (true) {
                        val t = target()
                        if (t != null) {
                            requested = t
                            return@synchronized t
                        }
                        if (demands.isEmpty() || gone) {
                            filler = null
                            return
                        }
                        awaitSignal()
                    }
                    @Suppress("UNREACHABLE_CODE") error("unreachable")
                }
                try {
                    throwSyncFailure()
                    fetch(start)
                } catch (e: StorageError) {
                    if (onStorageFull()) continue
                    synchronized(this) {
                        if (lowSpace || demands.none { d -> d.priority == Priority.READ }) {
                            error = e
                            fatal = true
                        } else {
                            lowSpace = true
                        }
                        invalidateTarget()
                        notifyWaiters()
                    }
                } catch (e: WrongFile) {
                    fail(e)
                } catch (e: HttpStatus) {
                    if (e.code in 400..499 && e.code != 401) {
                        fail(e)
                    } else {
                        backOff(e)
                    }
                } catch (e: IOException) {
                    val cancelled = synchronized(this) { call?.isCanceled() == true }
                    if (cancelled) continue
                    backOff(e)
                } finally {
                    synchronized(this) {
                        call = null
                        requested = -1
                        dropPart()
                    }
                }
            }
        }

        private fun dropPart() {
            if (writing < 0) return
            if (!gone) partFile(writing).delete()
            writing = -1
            written = 0
        }

        /** Ends the part a broken connection was writing, but leaves its bytes for [fetch] to continue. */
        private fun keepPart() {
            val version = writingVersion
            if (gone || writing < 0 || written == 0L || version == null) return dropPart()
            dropKept()
            kept = KeptPart(writing, written, version)
            writing = -1
            written = 0
        }

        private fun dropKept() {
            val part = kept ?: return
            kept = null
            if (!gone) partFile(part.chunk).delete()
        }

        private fun fail(e: IOException) = synchronized(this) {
            error = e
            fatal = true
            invalidateTarget()
            notifyWaiters()
        }

        private fun backOff(e: IOException) = synchronized(this) {
            error = e
            keepPart() // It must stop being the chunk being written, or a reader waiting for more of it would sleep through the wait instead of failing.
            val attempt = failures++
            notifyWaiters()
            if (!gone && demands.isNotEmpty()) {
                val delays = longArrayOf(1_000, 2_000, 4_000, 8_000, 16_000, 30_000)
                awaitSignal(delays[minOf(attempt, 5)])
            }
        }

        /** Passes a failure in [store] on to the filler, which frees space or gives up. */
        private fun throwSyncFailure() = synchronized(this) {
            val failure = syncFailure
            syncFailure = null
            if (failure != null) throw StorageError(failure)
        }

        /** Syncs the whole part of chunk [i] and makes it the chunk. Runs on its own thread, since a sync can take long. */
        private fun store(i: Int) {
            val part = partFile(i)
            val failure = try {
                FileChannel.open(part.toPath(), StandardOpenOption.WRITE).use { channel -> channel.force(true) }
                null
            } catch (e: IOException) {
                e
            }
            synchronized(this) {
                if (gone) return
                try {
                    if (failure != null) throw failure
                    part.moveOver(chunkFile(i))
                    present.set(i)
                    presentCount++
                } catch (e: IOException) {
                    part.delete()
                    syncFailure = e
                }
                syncing = -1
                wake()
            }
            touch()
        }

        /** Changes when the file on the server does; null if the server doesn't tell. Jellyfin sends only Last-Modified. */
        private fun fileVersion(r: Response): String? {
            val etag = r.header("ETag")
            // A weak ETag may stay the same when bytes change.
            return if (etag != null && !etag.startsWith("W/")) etag else r.header("Last-Modified")
        }

        private fun fetch(start: Int) {
            val resume = synchronized(this) { kept?.takeIf { part -> part.chunk == start } }
            val from = start.toLong() * chunkSize + (resume?.bytes ?: 0L)
            val c = synchronized(this) {
                val request = Request.Builder().url(url!!()).header("Range", "bytes=$from-").build()
                val newCall = http.newCall(request)
                call = newCall
                newCall
            }
            c.execute().use { r ->
                if (!r.isSuccessful) throw HttpStatus(r.code)
                val ranged = r.code == 206
                val range = r.header("Content-Range")
                val begin: Long? = when {
                    !ranged -> 0L
                    range == null -> null
                    else -> range.substringAfter("bytes ").substringBefore('-').toLongOrNull()
                }
                val version = if (ranged) fileVersion(r) else null
                // The file may have been replaced since, or the part removed. The next request starts at the chunk.
                // If-Range would make the server send a replaced file from byte 0 instead.
                if (resume != null && ranged && (begin != from || version != resume.version || partFile(start).length() != resume.bytes)) {
                    synchronized(this) { dropKept() }
                    return
                }
                val expectedBegin = if (ranged) from else 0L
                if (begin != expectedBegin) throw IOException("unexpected range $range")
                val total = if (ranged) {
                    range!!.substringAfter('/').toLongOrNull() ?: -1L
                } else {
                    r.body.contentLength()
                }
                synchronized(this) {
                    // Once gone, the folder may belong to a new entry, and so may its length file.
                    if (gone) return
                    val expected = if (length >= 0) length else expectedSize
                    if (total < 0 || expected != null && total != expected) throw WrongFile("$total bytes, expected $expected")
                    if (length < 0) {
                        try {
                            folder.mkdirs()
                            File(folder, "length").writeAtomically("$total")
                        } catch (e: IOException) {
                            throw StorageError(e)
                        }
                        length = total
                        invalidateTarget()
                        notifyWaiters()
                    }
                    error = null
                }
                val input = r.body.byteStream()
                val buf = ByteArray(64 * 1024)
                var pos = begin
                var lastFlush = System.nanoTime() - FLUSH_NANOS
                while (pos < length) {
                    val i = (pos / chunkSize).toInt()
                    val end = i.toLong() * chunkSize + chunkLength(i)
                    // Opened under the lock while the target is i, so the entry is not gone and the part is its own.
                    val out: FileOutputStream? = synchronized(this) {
                        val next = target()
                        when {
                            present[i] -> null
                            next == i -> {
                                val resumed = resume != null && pos == from
                                writing = i
                                written = if (resumed) resume.bytes else 0
                                writingVersion = version
                                if (kept?.chunk == i) kept = null
                                try {
                                    FileOutputStream(partFile(i), resumed)
                                } catch (e: IOException) {
                                    throw StorageError(e)
                                }
                            }
                            // A server that ignores the range sends from byte 0. Skip ahead to the wanted chunk rather than request again at once.
                            !ranged && next != null && i < next -> null
                            else -> return
                        }
                    }
                    if (out == null) {
                        // Only a server that ignores the range sends a chunk that is already here or not wanted. Skip it, since later ones may be wanted.
                        if (ranged) return
                        while (pos < end) {
                            val n = input.read(buf, 0, minOf(buf.size.toLong(), end - pos).toInt())
                            if (n < 0) throw IOException("ended at $pos")
                            pos += n
                        }
                        continue
                    }
                    out.use {
                        var filled = 0
                        while (pos < end) {
                            val n = input.read(buf, filled, minOf((buf.size - filled).toLong(), end - pos).toInt())
                            if (n < 0) throw IOException("ended at $pos of $length bytes")
                            pos += n
                            filled += n
                            val now = System.nanoTime()
                            if (pos < end && filled < buf.size && now - lastFlush < FLUSH_NANOS) continue
                            lastFlush = now
                            try {
                                out.write(buf, 0, filled)
                            } catch (e: IOException) {
                                throw StorageError(e)
                            }
                            synchronized(this) {
                                written += filled
                                if (version != null) failures = 0
                                // Only readers care about part of a chunk; download() would wake for nothing.
                                if (waitingReaders > 0) notifyWaiters()
                                if (target() != i) return
                            }
                            filled = 0
                        }
                    }
                    synchronized(this) {
                        // One sync at a time, so a slow disk holds the fetch back instead of piling up parts.
                        while (syncing >= 0 && !gone) awaitSignal()
                        if (gone) return
                        throwSyncFailure()
                        syncing = i
                        writing = -1
                        written = 0
                        failures = 0
                        invalidateTarget()
                        thread(name = "store-$key-$i", isDaemon = true) { store(i) }
                    }
                }
            }
        }
    }
}
