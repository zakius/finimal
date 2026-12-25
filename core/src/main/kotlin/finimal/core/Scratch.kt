package finimal.core

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.NoSuchFileException
import java.nio.file.StandardOpenOption
import java.util.BitSet
import java.util.TreeMap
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

/** How many unfinished chunks an entry keeps for later. Resuming a film leaves three: its start, its index and the resume point. */
private const val MAX_PARTS = 4

/**
 * The bytes in the part of a chunk that isn't whole, by their offset in the chunk. A seek starts in the middle of a
 * chunk, so there can be gaps. All of them come from file [version] on the server; null if the server didn't tell.
 */
private class Part(val version: String?) {
    /** Start and end of each run of bytes. There is a gap between any two. */
    private val runs = TreeMap<Long, Long>()

    val bytes get() = runs.entries.sumOf { run -> run.value - run.key }
    val end get() = runs.lastEntry()?.value ?: 0L

    fun firstMissing(from: Long): Long {
        val run = runs.floorEntry(from)
        return if (run != null && run.value > from) run.value else from
    }

    /** Where the gap at [offset] ends, or null if nothing follows it. */
    fun gapEnd(offset: Long): Long? = runs.higherKey(offset)

    /** Adds bytes that fill a gap or the beginning of one. */
    fun add(from: Long, to: Long) {
        val before = runs.lowerEntry(from)
        val start = if (before != null && before.value == from) before.key else from
        val end = runs.remove(to) ?: to
        runs[start] = end
    }
}

/**
 * Server files kept on disk in fixed-size chunks. Streaming and downloads share them, so bytes fetched by one are
 * read by the other. Each entry is a folder per file version (its key) holding a `length` file, the whole chunks
 * `0`, `1`, and so on, and `<n>.part` for a chunk being written or synced. A chunk file appears only after all of it
 * is on disk and synced. A crash leaves only `.part` files, which are fetched again.
 *
 * One filler thread per entry fetches what its open [Demand]s ask for. It hands each whole chunk to a thread that
 * syncs and renames it, and fetches the next one meanwhile. Readers never fetch. They wait for the filler and read the
 * chunk it is writing as the bytes arrive.
 */
class Scratch(val dir: File, private val http: OkHttpClient, val chunkSize: Int = 4 * 1024 * 1024) {
    private val entries = HashMap<String, Entry>()
    @Volatile private var closed = false
    /** How far a response may run through unwanted bytes to a wanted one. On a slow link a new request takes about as long as 256 KiB. */
    private val near = chunkSize / 16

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
        /** Oldest first, with the chunk in [writing] but not the one in [syncing]. Only the filler changes it. */
        private val parts = LinkedHashMap<Int, Part>()
        /**
         * Whether a reader's fetch starts at the byte it wants, not at that byte's chunk. That leaves gaps, so it ends
         * once an answer can't be joined to the bytes here: no range, no version or another file.
         */
        private var exact = true
        /** A whole chunk that [store] is syncing; its bytes are still in its part. */
        private var syncing = -1
        private var syncFailure: IOException? = null
        private var url: (() -> String)? = null
        private var expectedSize: Long? = null
        private val demands = ArrayList<Demand>()
        private var seq = 0L
        private var filler: Thread? = null
        private var call: Call? = null
        /** The position in the file that [call] has reached; -1 when there is none. */
        private var at = -1L
        /** Whether [call] got the file from byte 0 instead of the range it asked for, as a new request would too. */
        private var rangeIgnored = false
        /** The last failure, until a request works again. */
        private var error: IOException? = null
        /** Failures in a row without a chunk stored or a part continued between them; sets how long [backOff] waits. */
        private var failures = 0
        private var fatal = false
        private var lowSpace = false
        private var gone = false
        private var touched = 0L
        private var targetDirty = true
        private var cachedTarget: Long? = null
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

        /** Bytes on disk, those of unfinished chunks too. */
        @Synchronized
        fun bytes(): Long {
            if (length < 0) return 0
            val last = chunks() - 1
            var bytes = presentCount.toLong() * chunkSize
            if (presentCount > 0 && present[last]) bytes += chunkLength(last) - chunkSize
            if (syncing >= 0) bytes += chunkLength(syncing)
            return bytes + parts.values.sumOf { part -> part.bytes }
        }

        fun touched(): Long = folder.lastModified()

        /** How many bytes from [from] can be read without waiting for the network. */
        @Synchronized
        fun contiguous(from: Long): Long {
            if (length < 0 || from >= length) return 0
            return firstMissing(from) - from
        }

        /** The first chunk from [first] on that still has to be fetched. */
        private fun nextMissing(first: Int): Int {
            val i = present.nextClearBit(first)
            return if (i == syncing) present.nextClearBit(i + 1) else i
        }

        /** The first byte from [from] on that still has to be fetched, or [length]. */
        private fun firstMissing(from: Long): Long {
            var pos = from
            while (pos < length) {
                val i = (pos / chunkSize).toInt()
                val next = nextMissing(i)
                if (next == i) {
                    val chunkStart = i.toLong() * chunkSize
                    val missing = parts[i]?.firstMissing(pos - chunkStart) ?: return pos
                    if (missing < chunkLength(i)) return chunkStart + missing
                }
                pos = maxOf(next, i + 1).toLong() * chunkSize
            }
            return length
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
            // While the call waits for its headers and nobody wants anything, it may go on: a player often closes a request
            // and asks for the same bytes again a moment later.
            val unwanted = if (next == null) writing >= 0 else at >= 0 && !isNear(next)
            if (unwanted) call?.cancel()
        }

        /** Whether [call] gets to [wanted] sooner than a new request would. */
        private fun isNear(wanted: Long) = wanted >= at && (rangeIgnored || wanted <= at + near)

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
                val n = try {
                    var part: FileChannel? = null
                    val available = synchronized(this) {
                        while (true) {
                            if (gone) throw InterruptedIOException("closed")
                            if (length in 0..pos) return -1
                            val held = (parts[i]?.firstMissing(inChunk) ?: inChunk) - inChunk
                            when {
                                length >= 0 && present[i] -> {
                                    isCompleteChunk = true
                                    return@synchronized chunkLength(i) - inChunk
                                }
                                syncing == i || held > 0 -> {
                                    // Under the lock, because a part can be dropped and another one take its name, with a gap at [pos].
                                    // On Windows, only a FileChannel (not a RandomAccessFile) lets the filler rename the part while it is open.
                                    part = FileChannel.open(partFile(i).toPath())
                                    return@synchronized if (syncing == i) chunkLength(i) - inChunk else held
                                }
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
                    val target = ByteBuffer.wrap(buf, off, minOf(len.toLong(), available).toInt())
                    if (isCompleteChunk && reader != null) {
                        reader.channelFor(i, chunkFile(i)).read(target, inChunk)
                    } else {
                        val channel = part ?: FileChannel.open(chunkFile(i).toPath())
                        channel.use { it.read(target, inChunk) }
                    }
                } catch (e: IOException) {
                    if (isCompleteChunk && reader != null) reader.close()
                    // The chunk may have been deleted since the check above, or on Windows be on its way out, which it
                    // reports as AccessDenied. Retry until the deadline.
                    val fileGone = e is NoSuchFileException || e is AccessDeniedException
                    if (!fileGone || System.currentTimeMillis() > deadline) throw e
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
                var mostBytes = -1L
                var lastProgress = System.currentTimeMillis()
                while (true) {
                    val (bytes, total) = synchronized(this) {
                        if (complete) return
                        if (gone) throw InterruptedIOException("closed")
                        if (fatal) throw error!!
                        if (lowSpace) throw StorageError(IOException("storage full"))
                        bytes() to length
                    }
                    val now = System.currentTimeMillis()
                    // On a slow link one chunk can take longer than stallMs. Bytes fetched again after they were lost don't count.
                    if (bytes > mostBytes) {
                        mostBytes = bytes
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

        /** The position in the file to fetch from next. */
        private fun target(): Long? {
            if (!targetDirty) return cachedTarget
            val result = computeTarget()
            cachedTarget = result
            targetDirty = false
            return result
        }

        private fun computeTarget(): Long? {
            if (gone || fatal) return null
            val eligible = demands.filter { d -> !lowSpace || d.priority == Priority.READ }
            val order = eligible.sortedWith(compareBy<Demand> { d -> d.priority }.thenByDescending { d -> d.seq })
            if (length < 0) {
                val first = order.firstOrNull() ?: return null
                return first.position - first.position % chunkSize
            }
            for (d in order) {
                if (d.position >= length) continue
                // A buffer or download needs all of its first chunk.
                val from = if (exact && d.priority == Priority.READ) d.position else d.position - d.position % chunkSize
                val end = if (d.ahead == Long.MAX_VALUE) {
                    length
                } else {
                    ((d.position + d.ahead + chunkSize - 1) / chunkSize * chunkSize).coerceAtMost(length)
                }
                val missing = firstMissing(from)
                if (missing < end) return missing
            }
            return null
        }

        private fun fill() {
            while (true) {
                val start = synchronized(this) {
                    while (true) {
                        val t = target()
                        if (t != null) {
                            at = t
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
                    synchronized(this) { dropParts() }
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
                        at = -1
                        rangeIgnored = false
                        endPart()
                    }
                }
            }
        }

        /**
         * Stops writing a part. Its bytes stay for a later [fetch] to add to, unless their version is unknown. A whole part
         * ends here only when it couldn't be stored, and must go, because no fetch would come back to it.
         */
        private fun endPart() {
            val i = writing
            writing = -1
            val part = parts[i] ?: return
            if (part.version == null || part.bytes == 0L || part.bytes == chunkLength(i)) dropPart(i)
        }

        private fun dropPart(i: Int) {
            parts.remove(i)
            if (!gone) partFile(i).delete()
            invalidateTarget()
        }

        /** Drops every part after an answer that can't be joined to them, and keeps readers from leaving gaps again. */
        private fun startOver() {
            exact = false
            invalidateTarget()
            dropParts()
        }

        private fun dropParts() = parts.keys.toList().forEach(::dropPart)

        /** Adds an empty part for chunk [i], in place of the oldest one no reader is in when there are too many. */
        private fun newPart(i: Int, version: String?): Part {
            if (parts.size >= MAX_PARTS) {
                val read = demands.filter { d -> d.priority == Priority.READ }.map { d -> (d.position / chunkSize).toInt() }
                parts.keys.firstOrNull { it !in read }?.let(::dropPart)
            }
            return Part(version).also { parts[i] = it }
        }

        private fun fail(e: IOException) = synchronized(this) {
            error = e
            fatal = true
            invalidateTarget()
            notifyWaiters()
        }

        private fun backOff(e: IOException) = synchronized(this) {
            error = e
            endPart() // It must stop being the chunk being written, or a reader waiting for more of it would sleep through the wait instead of failing.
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

        private fun fetch(from: Long) {
            val first = (from / chunkSize).toInt()
            val firstStart = first.toLong() * chunkSize
            var stop = Long.MAX_VALUE
            val c = synchronized(this) {
                val gapEnd = parts[first]?.gapEnd(from - firstStart)
                if (gapEnd != null) stop = firstStart + gapEnd
                val range = if (gapEnd != null) "bytes=$from-${stop - 1}" else "bytes=$from-"
                val request = Request.Builder().url(url!!()).header("Range", range).build()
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
                val expectedBegin = if (ranged) from else 0L
                if (begin == null || begin != expectedBegin && from == firstStart) throw IOException("unexpected range $range")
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
                    if (version == null || begin != from) startOver()
                    if (!ranged) {
                        at = 0
                        rangeIgnored = true
                    }
                }
                if (begin != expectedBegin) return
                if (!ranged) stop = Long.MAX_VALUE
                val input = r.body.byteStream()
                val buf = ByteArray(64 * 1024)
                var pos = begin
                var lastFlush = System.nanoTime() - FLUSH_NANOS
                while (pos < minOf(stop, length)) {
                    val i = (pos / chunkSize).toInt()
                    val chunkStart = i.toLong() * chunkSize
                    var end = minOf(stop, chunkStart + chunkLength(i))
                    var continued = false
                    // Opened under the lock while this chunk is wanted, so the entry is not gone and the part is its own.
                    val out: RandomAccessFile? = synchronized(this) {
                        val old = parts[i]
                        // The file may have been replaced since, or the part removed.
                        if (old != null && (old.version != version || partFile(i).length() < old.end)) startOver()
                        val next = target()
                        if (next == null || next < pos || ranged && next > pos + near) return
                        // A server that ignores the range sends from byte 0. Skip ahead to the wanted byte rather than request again at once.
                        val skipTo = if (ranged) firstMissing(pos) else next
                        if (skipTo > pos) {
                            at = pos
                            end = minOf(stop, skipTo)
                            return@synchronized null
                        }
                        at = pos
                        writing = i
                        val part = parts[i] ?: newPart(i, version)
                        continued = part.bytes > 0
                        val gapEnd = part.gapEnd(pos - chunkStart)
                        if (gapEnd != null) end = minOf(end, chunkStart + gapEnd)
                        try {
                            RandomAccessFile(partFile(i), "rw").apply { seek(pos - chunkStart) }
                        } catch (e: IOException) {
                            throw StorageError(e)
                        }
                    }
                    if (out == null) {
                        while (pos < end) {
                            val n = input.read(buf, 0, minOf(buf.size.toLong(), end - pos).toInt())
                            if (n < 0) throw IOException("ended at $pos")
                            pos += n
                            // The wanted byte can be gigabytes away, and the player may close or seek on the way there.
                            synchronized(this) {
                                at = pos
                                val next = target()
                                if (next == null || next < pos) return
                                if (!ranged) end = minOf(end, next)
                            }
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
                                parts.getValue(i).add(pos - filled - chunkStart, pos - chunkStart)
                                at = pos
                                invalidateTarget()
                                if (continued) failures = 0
                                // Only readers care about part of a chunk; download() would wake for nothing.
                                if (waitingReaders > 0) notifyWaiters()
                                val next = target()
                                if (pos < end && (next == null || !isNear(next))) return
                            }
                            filled = 0
                        }
                    }
                    synchronized(this) {
                        if (parts.getValue(i).firstMissing(0) < chunkLength(i)) {
                            endPart()
                            return@synchronized
                        }
                        // One sync at a time, so a slow disk holds the fetch back instead of piling up parts.
                        while (syncing >= 0 && !gone) awaitSignal()
                        if (gone) return
                        throwSyncFailure()
                        parts.remove(i)
                        syncing = i
                        writing = -1
                        failures = 0
                        invalidateTarget()
                        thread(name = "store-$key-$i", isDaemon = true) { store(i) }
                    }
                }
            }
        }
    }
}
