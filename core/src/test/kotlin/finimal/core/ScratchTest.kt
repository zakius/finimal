package finimal.core

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

class ScratchTest {
    private val chunk = 64 * 1024
    private val content = ByteArray(16 * chunk + 1234) { (it * 31 % 251).toByte() }

    @Volatile private var honorRange = true
    @Volatile private var status = 200
    @Volatile private var failFirst = 0
    @Volatile private var dropAfter = -1L
    /** Every response breaks off after this many bytes. */
    @Volatile private var dropEvery = -1L
    @Volatile private var bytesPerSecond = Long.MAX_VALUE
    @Volatile private var hang = false
    /** What the server sends, so a test can replace the file. Each version has its own [lastModified]. */
    @Volatile private var served = content
    @Volatile private var lastModified: String? = "Mon, 14 Dec 2026 10:43:48 GMT"
    /** The server answers a range from the start of the chunk it falls in, and says so. */
    @Volatile private var alignRange = false
    private val starts = CopyOnWriteArrayList<Long>()
    /** The Range headers, without "bytes=". */
    private val ranges = CopyOnWriteArrayList<String>()
    private val sent = AtomicLong()

    private val origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool()
        createContext("/f") { ex ->
            try {
                val rangeHeader = ex.requestHeaders.getFirst("Range")
                val from = if (rangeHeader != null) rangeHeader.removePrefix("bytes=").substringBefore('-').toLong() else null
                starts += from ?: 0
                ranges += rangeHeader.orEmpty().removePrefix("bytes=")
                if (hang) Thread.sleep(60_000)
                if (failFirst > 0) {
                    failFirst--
                    ex.sendResponseHeaders(503, -1)
                    return@createContext
                }
                if (status != 200) {
                    ex.sendResponseHeaders(status, -1)
                    return@createContext
                }
                val content = served
                if (lastModified != null) ex.responseHeaders.add("Last-Modified", lastModified)
                var start = if (from != null && honorRange) from.toInt() else 0
                if (alignRange) start -= start % chunk
                val last = rangeHeader?.substringAfter('-')?.toIntOrNull()
                val end = if (last != null && honorRange) last + 1 else content.size
                if (from != null && honorRange) {
                    ex.responseHeaders.add("Content-Range", "bytes $start-${end - 1}/${content.size}")
                    ex.sendResponseHeaders(206, (end - start).toLong())
                } else {
                    ex.sendResponseHeaders(200, content.size.toLong())
                }
                val drop = if (dropEvery >= 0) dropEvery else dropAfter
                dropAfter = -1
                var pos = start
                val began = System.nanoTime()
                while (pos < end) {
                    val n = minOf(8192, end - pos)
                    if (drop >= 0 && pos - start >= drop) {
                        ex.close()
                        return@createContext
                    }
                    ex.responseBody.write(content, pos, n)
                    ex.responseBody.flush()
                    sent.addAndGet(n.toLong())
                    pos += n
                    if (bytesPerSecond != Long.MAX_VALUE) {
                        val due = (pos - start) * 1_000_000_000L / bytesPerSecond - (System.nanoTime() - began)
                        if (due > 0) Thread.sleep(due / 1_000_000, (due % 1_000_000).toInt())
                    }
                }
            } catch (e: IOException) {
            } finally {
                ex.close()
            }
        }
        start()
    }
    private val url = "http://127.0.0.1:${origin.address.port}/f"
    private val http = OkHttpClient()
    private val dir = Files.createTempDirectory("scratch").toFile()
    private var scratch = Scratch(dir, http, chunk)
    private var server = ScratchServer({ scratch }, ahead = 4L * chunk, waitMs = 5_000)

    @AfterTest fun stop() {
        server.close()
        scratch.close()
        origin.stop(0)
        dir.deleteRecursively()
    }

    private fun entry(key: String = "k", size: Long? = content.size.toLong()): Scratch.Entry {
        val e = scratch.entry(key)
        e.source({ url }, size)
        return e
    }

    private fun get(key: String = "k", range: String? = null): Response {
        val request = Request.Builder().url(server.url(key))
        if (range != null) request.header("Range", range)
        return http.newCall(request.build()).execute()
    }

    private fun slice(from: Int, to: Int = content.size) = content.copyOfRange(from, to)

    private fun onDisk(vararg chunks: Int, key: String = "k"): File {
        val folder = File(dir, key)
        folder.mkdirs()
        File(folder, "length").writeText("${content.size}")
        for (i in chunks) File(folder, "$i").writeBytes(slice(i * chunk, (i + 1) * chunk))
        return folder
    }

    private fun reopen() {
        server.close()
        scratch.close()
        scratch = Scratch(dir, http, chunk)
        server = ScratchServer({ scratch }, ahead = 4L * chunk, waitMs = 5_000)
    }

    @Test fun streamsWholeFileThroughProxy() {
        entry()
        get().use { r ->
            assertEquals(200, r.code)
            assertEquals("${content.size}", r.header("Content-Length"))
            assertContentEquals(content, r.body.bytes())
        }
    }

    @Test fun aRangeOfAFileOfUnknownLengthStartsAtItsChunk() {
        entry()
        get(range = "bytes=500000-").use { r ->
            assertEquals(206, r.code)
            assertEquals("bytes 500000-${content.size - 1}/${content.size}", r.header("Content-Range"))
            assertContentEquals(slice(500000), r.body.bytes())
        }
        assertEquals(7L * chunk, starts.first())
    }

    @Test fun closedRangeReturnsJustThoseBytes() {
        entry()
        get(range = "bytes=100-199").use { r ->
            assertEquals(206, r.code)
            assertContentEquals(slice(100, 200), r.body.bytes())
        }
    }

    @Test fun downloadedFilePlaysOfflineAfterRestart() {
        entry().download()
        assertTrue(scratch.entry("k").complete)
        origin.stop(0)
        reopen()
        val e = entry()
        assertTrue(e.complete)
        assertEquals(content.size.toLong(), e.bytes())
        get(range = "bytes=70000-").use { r -> assertContentEquals(slice(70000), r.body.bytes()) }
    }

    @Test fun readerGetsBytesBeforeTheirChunkIsWhole() {
        bytesPerSecond = 32 * 1024
        entry()
        val began = System.currentTimeMillis()
        get().use { r ->
            val first = ByteArray(8192)
            r.body.byteStream().readNBytes(first, 0, first.size)
            assertTrue(System.currentTimeMillis() - began < 1_500, "first bytes took ${System.currentTimeMillis() - began} ms")
            assertContentEquals(slice(0, 8192), first)
        }
    }

    @Test fun seekElsewherePreemptsTheFill() {
        bytesPerSecond = 64 * 1024
        entry()
        val slow = get()
        slow.body.byteStream().read(ByteArray(10))
        val began = System.currentTimeMillis()
        get(range = "bytes=${12 * chunk}-").use { r ->
            val first = ByteArray(1000)
            r.body.byteStream().readNBytes(first, 0, first.size)
            assertContentEquals(slice(12 * chunk, 12 * chunk + 1000), first)
        }
        assertTrue(System.currentTimeMillis() - began < 2_000, "seek took ${System.currentTimeMillis() - began} ms")
        assertTrue(12L * chunk in starts)
        slow.close()
    }

    @Test fun downloadAndReaderShareTheFill() {
        entry()
        val done = thread { scratch.entry("k").download() }
        get(range = "bytes=300000-").use { r -> assertContentEquals(slice(300000), r.body.bytes()) }
        done.join(10_000)
        assertTrue(scratch.entry("k").complete)
        reopen()
        entry()
        get().use { r -> assertContentEquals(content, r.body.bytes()) }
    }

    @Test fun droppedConnectionResumesAtTheFirstMissingChunk() {
        dropAfter = 3L * chunk + 100
        entry().download()
        assertTrue(starts.size >= 2, "starts $starts")
        // The bytes after chunk 2 may or may not have reached the part before the drop.
        assertEquals(3L, starts[1] / chunk)
        reopen()
        entry()
        get().use { r -> assertContentEquals(content, r.body.bytes()) }
    }

    @Test fun aConnectionThatDropsAfterProgressIsRetriedWithoutALongerWait() {
        // Part of a chunk after a whole one: its sync ends before the drop, as with 4 MiB chunks, and doesn't cut the wait.
        dropEvery = 4L * chunk + chunk * 7 / 8
        bytesPerSecond = 2 * 1024 * 1024
        val began = System.currentTimeMillis()
        entry().download()
        val took = System.currentTimeMillis() - began
        // How far each connection gets depends on when its last bytes reached the part.
        assertEquals(4, starts.size, "starts $starts")
        assertEquals(starts.toList(), starts.sorted())
        // Three drops: waits of 1 s each, not 1, 2 and 4 s.
        assertTrue(took < 5_500, "took $took ms")
    }

    @Test fun aDownloadGetsThroughWhenNoConnectionLastsForAWholeChunk() {
        val others = (0..15).filter { it != 5 }
        onDisk(*others.toIntArray())
        dropEvery = chunk / 4L
        // Four connections, 1 s apart: longer than the stall limit, but each one adds bytes.
        entry().download(stallMs = 2_500)
        assertTrue(starts.size >= 4, "starts $starts")
        assertStored(content)
    }

    /** Breaks the first connection halfway chunk 0, then runs [change] during the wait before the retry and downloads the file. */
    private fun downloadBrokenAtHalfAChunk(change: () -> Unit) {
        dropAfter = chunk / 2L
        val e = entry()
        e.demand(0, Long.MAX_VALUE, Scratch.Priority.BUFFER).use {
            assertFailsWith<java.io.InterruptedIOException> { e.read(chunk / 2L, ByteArray(10), 0, 10, 5_000) }
            change()
            e.download()
        }
    }

    /** Where each request started; "kept" is somewhere in the half chunk, since the last few milliseconds before a break may not reach the disk. */
    private fun requests() = starts.map { if (it in 1..chunk / 2) "kept" else "$it" }

    private fun assertStored(expected: ByteArray) {
        reopen()
        val e = entry()
        assertTrue(e.complete)
        get().use { r -> assertContentEquals(expected, r.body.bytes()) }
    }

    private val replacement = ByteArray(content.size) { (it * 17 % 241).toByte() }

    @Test fun aBrokenChunkIsContinuedWhereItStopped() {
        downloadBrokenAtHalfAChunk {}
        assertEquals(listOf("0", "kept"), requests())
        assertStored(content)
    }

    @Test fun aFileReplacedOnTheServerIsNotMixedIntoABrokenChunk() {
        downloadBrokenAtHalfAChunk {
            served = replacement
            lastModified = "Tue, 15 Dec 2026 10:43:48 GMT"
        }
        assertEquals(listOf("0", "kept", "0"), requests())
        assertStored(replacement)
    }

    @Test fun aBrokenChunkStartsOverWhenTheServerDoesNotTellVersionsApart() {
        lastModified = null
        downloadBrokenAtHalfAChunk { served = replacement }
        assertEquals(listOf(0L, 0L), starts.toList())
        assertStored(replacement)
    }

    @Test fun aBrokenChunkStartsOverWhenTheServerIgnoresTheRange() {
        downloadBrokenAtHalfAChunk {
            served = replacement
            honorRange = false
        }
        assertStored(replacement)
    }

    @Test fun aBrokenChunkStartsOverWhenTheServerAnswersFromAnotherOffset() {
        downloadBrokenAtHalfAChunk { alignRange = true }
        assertEquals(listOf("0", "kept", "0"), requests())
        assertStored(content)
    }

    @Test fun aBrokenChunkStartsOverWhenItsPartIsGone() {
        downloadBrokenAtHalfAChunk { assertTrue(File(dir, "k/0.part").delete()) }
        assertEquals(listOf("0", "kept", "0"), requests())
        assertStored(content)
    }

    @Test fun aFileOfAnotherSizeIsRejectedAfterABrokenChunk() {
        assertFailsWith<WrongFile> {
            downloadBrokenAtHalfAChunk { served = content.copyOf(content.size + 1) }
        }
    }

    @Test fun aBrokenChunkIsContinuedAfterAReaderElsewhere() {
        downloadBrokenAtHalfAChunk {
            get(range = "bytes=${12 * chunk}-${13 * chunk - 1}").use { r -> assertContentEquals(slice(12 * chunk, 13 * chunk), r.body.bytes()) }
        }
        assertEquals(listOf("0", "${12 * chunk}", "kept"), requests().take(3))
        assertStored(content)
    }

    @Test fun aBrokenChunkOfADeletedEntryIsNotContinued() {
        dropAfter = chunk / 2L
        val old = entry()
        old.demand(0, Long.MAX_VALUE, Scratch.Priority.BUFFER).use {
            assertFailsWith<java.io.InterruptedIOException> { old.read(chunk / 2L, ByteArray(10), 0, 10, 5_000) }
        }
        assertTrue(scratch.delete("k"))
        served = replacement
        entry().download()
        assertEquals(listOf(0L, 0L), starts.toList())
        assertStored(replacement)
    }

    @Test fun aContinuedChunkThatCannotBeStoredIsFetchedAgain() {
        scratch.onStorageFull = { File(dir, "k/0").deleteRecursively() }
        downloadBrokenAtHalfAChunk { File(dir, "k/0/x").mkdirs() }
        assertTrue(starts.count { it == 0L } >= 2, "starts $starts")
        assertStored(content)
    }

    /** Reads a few bytes at [at] the way a player does after a seek, and leaves. */
    private fun peek(e: Scratch.Entry, at: Int) {
        e.demand(at.toLong(), 100, Scratch.Priority.READ).use {
            val buf = ByteArray(100)
            val n = e.read(at.toLong(), buf, 0, buf.size, 5_000)
            assertContentEquals(slice(at, at + n), buf.copyOf(n))
        }
    }

    private fun parts() = File(dir, "k").list().orEmpty().filter { it.endsWith(".part") }

    @Test fun aSeekFetchesFromTheWantedByteAndTheBufferFillsTheGap() {
        onDisk()
        val at = 5 * chunk + chunk / 2
        val e = entry()
        e.demand(at.toLong(), chunk.toLong(), Scratch.Priority.READ).use {
            awaitTrue("the window is full") { e.contiguous(at.toLong()) >= chunk + chunk / 2 }
            e.download()
        }
        assertEquals(listOf("$at-", "0-", "${7 * chunk}-"), ranges.toList())
        assertStored(content)
    }

    @Test fun aReaderAndABufferShareTheChunkTheReaderIsIn() {
        onDisk()
        bytesPerSecond = 1024 * 1024
        val e = entry()
        val at = 5L * chunk + chunk / 2
        e.demand(at, 2L * chunk, Scratch.Priority.READ).use {
            assertTrue(e.read(at, ByteArray(10), 0, 10, 5_000) > 0)
            e.demand(5L * chunk, Long.MAX_VALUE, Scratch.Priority.BUFFER).use {
                awaitTrue("the buffer is full") { (5..16).all { i -> File(dir, "k/$i").exists() } }
            }
        }
        // The reader's bytes come first, then the gap before them, then the rest.
        assertEquals(listOf("$at-", "${5 * chunk}-${at - 1}", "${8 * chunk}-"), ranges.toList())
        e.download()
        assertStored(content)
    }

    @Test fun aChunkIsFilledAroundThreeSeeks() {
        onDisk()
        bytesPerSecond = 32 * 1024
        val e = entry()
        for (eighth in listOf(6, 4, 2)) peek(e, 5 * chunk + eighth * chunk / 8)
        assertEquals(listOf("5.part"), parts())
        bytesPerSecond = Long.MAX_VALUE
        e.download()
        assertStored(content)
        // Before, between and after the three runs, each byte is asked for once.
        val gaps = ranges.drop(3).filter { it.substringBefore('-').toInt() / chunk == 5 }
        assertTrue(gaps.size >= 3, "ranges $ranges")
    }

    @Test fun sequentialReadingAndDownloadsTakeOneRequest() {
        // With a window, the fetch would end whenever it gets that far ahead of the reader.
        server.close()
        server = ScratchServer({ scratch }, ahead = Long.MAX_VALUE, waitMs = 5_000)
        onDisk()
        entry()
        get(range = "bytes=${chunk / 2}-").use { r -> assertContentEquals(slice(chunk / 2), r.body.bytes()) }
        assertEquals(listOf("${chunk / 2}-"), ranges.toList())
        assertTrue(scratch.delete("k"))
        ranges.clear()
        entry().download()
        assertEquals(listOf("0-"), ranges.toList())
    }

    @Test fun aFileReplacedAfterASeekIsNotMixedIntoItsGap() {
        onDisk()
        val e = entry()
        peek(e, 5 * chunk + chunk / 2)
        served = replacement
        lastModified = "Tue, 15 Dec 2026 10:43:48 GMT"
        e.download()
        assertStored(replacement)
    }

    @Test fun aSeekStartsAtItsChunkWhenTheServerDoesNotTellVersionsApart() {
        onDisk()
        lastModified = null
        val e = entry()
        peek(e, 5 * chunk + chunk / 2)
        peek(e, 9 * chunk + chunk / 2)
        assertEquals(listOf(5 * chunk + chunk / 2, 5 * chunk, 9 * chunk).map { it.toLong() }, starts.toList())
        e.download()
        assertStored(content)
    }

    @Test fun aSeekWorksWhenTheServerIgnoresOrMovesTheRange() {
        onDisk()
        alignRange = true
        val e = entry()
        peek(e, 5 * chunk + chunk / 2)
        alignRange = false
        honorRange = false
        peek(e, 9 * chunk + chunk / 2)
        e.download()
        assertStored(content)
    }

    @Test fun abandonedSeeksLeaveAFewPartsThatCount() {
        onDisk()
        bytesPerSecond = 2 * 1024 * 1024
        val e = entry()
        for (i in 0..12) peek(e, i * chunk + chunk / 2)
        awaitTrue("the filler stops") { e.bytes() == parts().sumOf { File(dir, "k/$it").length() - chunk / 2 } }
        assertEquals(4, parts().size)
        bytesPerSecond = Long.MAX_VALUE
        e.download()
        assertEquals(content.size.toLong(), e.bytes())
        assertStored(content)
    }

    @Test fun aGapIsFilledOverConnectionsThatKeepBreaking() {
        val others = (0..15).filter { it != 5 }
        onDisk(*others.toIntArray())
        val e = entry()
        bytesPerSecond = 256 * 1024
        peek(e, 5 * chunk + chunk / 2)
        dropEvery = chunk / 4L
        bytesPerSecond = Long.MAX_VALUE
        e.download(stallMs = 2_500)
        assertEquals("${5 * chunk}-${5 * chunk + chunk / 2 - 1}", ranges[1])
        assertStored(content)
    }

    @Test fun aSeekBackInTheSameChunkDoesNotWaitForItsEnd() {
        onDisk()
        bytesPerSecond = 16 * 1024
        val e = entry()
        e.demand(5L * chunk + chunk / 2, Long.MAX_VALUE, Scratch.Priority.READ).use {
            assertTrue(e.read(5L * chunk + chunk / 2, ByteArray(10), 0, 10, 5_000) > 0)
            peek(e, 5 * chunk + 100)
        }
        assertEquals("${5 * chunk + 100}-${5 * chunk + chunk / 2 - 1}", ranges[1])
    }

    @Test fun aFailureTheFillerRecoveredFromDoesNotFailALaterRead() {
        dropAfter = chunk / 2L
        val e = entry()
        e.demand(0, 2L * chunk, Scratch.Priority.READ).use { demand ->
            val deadline = System.currentTimeMillis() + 10_000
            while (e.contiguous(0) < 2 * chunk && System.currentTimeMillis() < deadline) Thread.sleep(10)
            assertEquals(2L * chunk, e.contiguous(0))
            // The window is full and the filler idle, so this read waits for a new request.
            val buf = ByteArray(1000)
            demand.moveTo(8L * chunk)
            assertTrue(e.read(8L * chunk, buf, 0, buf.size, 5_000) > 0)
        }
    }

    @Test fun aReaderInAHalfFetchedChunkFailsWhenTheConnectionBreaks() {
        dropEvery = chunk / 2L
        bytesPerSecond = 256 * 1024
        val e = entry()
        e.demand(0, Long.MAX_VALUE, Scratch.Priority.READ).use {
            val began = System.currentTimeMillis()
            assertFailsWith<java.io.InterruptedIOException> { e.read(chunk / 2L, ByteArray(10), 0, 10, 10_000) }
            val took = System.currentTimeMillis() - began
            assertTrue(took < 5_000, "failed after $took ms")
        }
    }

    @Test fun leftoverPartIsDroppedAndFetchedAgain() {
        val folder = onDisk(0)
        File(folder, "1.part").writeBytes(ByteArray(500) { 9 })
        val e = entry()
        assertFalse(File(folder, "1.part").exists())
        e.download()
        assertFalse(0L in starts, "chunk 0 was on disk")
        assertTrue(1L * chunk in starts, "chunk 1 was only a .part")
        reopen()
        entry()
        get().use { r -> assertContentEquals(content, r.body.bytes()) }
    }

    @Test fun refusedFileFailsAtOnce() {
        status = 404
        val began = System.currentTimeMillis()
        assertEquals(404, assertFailsWith<HttpStatus> { entry().download() }.code)
        assertTrue(System.currentTimeMillis() - began < 2_000)
        get().use { r -> assertEquals(404, r.code) }
    }

    @Test fun wrongSizeIsRejected() {
        assertFailsWith<WrongFile> { entry(size = content.size + 1L).download() }
    }

    @Test fun passingServerErrorsAreRetried() {
        failFirst = 2
        entry().download()
        assertTrue(scratch.entry("k").complete)
    }

    @Test fun serverIgnoringRangeStillFillsCorrectly() {
        honorRange = false
        onDisk(1)
        entry().download()
        reopen()
        entry()
        get().use { r -> assertContentEquals(content, r.body.bytes()) }
    }

    @Test fun serverIgnoringRangeServesASeekWithOneRequest() {
        honorRange = false
        val e = entry()
        val from = 10 * chunk
        val got = java.io.ByteArrayOutputStream()
        e.demand(from.toLong(), Long.MAX_VALUE, Scratch.Priority.BUFFER).use {
            val buf = ByteArray(8192)
            while (true) {
                val n = e.read((from + got.size()).toLong(), buf, 0, buf.size, 5_000)
                if (n < 0) break
                got.write(buf, 0, n)
            }
        }
        assertContentEquals(slice(from), got.toByteArray())
        assertEquals(1, starts.size)
    }

    @Test fun aPlayerThatClosesStopsTheSkipToItsByte() {
        honorRange = false
        bytesPerSecond = 256 * 1024
        onDisk()
        entry().demand(15L * chunk, 100, Scratch.Priority.READ).use {
            awaitTrue("the skip begins") { sent.get() > chunk }
        }
        Thread.sleep(300)
        val before = sent.get()
        Thread.sleep(1_000)
        assertEquals(before, sent.get())
    }

    @Test fun aSeekWhileSkippingTakesWhatTheAnswerStillReaches() {
        honorRange = false
        bytesPerSecond = 512 * 1024
        onDisk()
        val e = entry()
        e.demand(15L * chunk, 100, Scratch.Priority.READ).use {
            awaitTrue("the skip begins") { sent.get() > chunk }
            peek(e, 6 * chunk + 100)
            peek(e, 11 * chunk + 100)
        }
        assertEquals(1, starts.size)
    }

    @Test fun hangingOriginTimesOutTheReader() {
        hang = true
        server.close()
        server = ScratchServer({ scratch }, ahead = 4L * chunk, waitMs = 500)
        entry()
        val began = System.currentTimeMillis()
        get().use { r -> assertEquals(504, r.code) }
        assertTrue(System.currentTimeMillis() - began < 3_000)
    }

    private fun awaitTrue(what: String, check: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 3_000
        while (!check()) {
            assertTrue(System.currentTimeMillis() < deadline, "not within 3 s: $what")
            Thread.sleep(5)
        }
    }

    @Test fun aSeekDoesNotWaitForAnAnswerNobodyWantsAnyMore() {
        hang = true
        val e = entry()
        e.demand(0, Long.MAX_VALUE, Scratch.Priority.BUFFER).use {
            awaitTrue("the buffer's request") { starts.isNotEmpty() }
            hang = false
            e.demand(8L * chunk, chunk.toLong(), Scratch.Priority.READ).use {
                val buf = ByteArray(1000)
                assertEquals(buf.size, e.read(8L * chunk, buf, 0, buf.size, 3_000))
                assertContentEquals(slice(8 * chunk, 8 * chunk + 1000), buf)
            }
        }
    }

    @Test fun aRequestSurvivesAMomentWithoutDemand() {
        hang = true
        val e = entry()
        e.demand(0, chunk.toLong(), Scratch.Priority.READ).use { awaitTrue("the first request") { starts.isNotEmpty() } }
        e.demand(0, chunk.toLong(), Scratch.Priority.READ).use {
            Thread.sleep(300)
            assertEquals(1, starts.size)
        }
    }

    @Test fun askingForTheSameChunkAgainContinuesItsFetch() {
        bytesPerSecond = 16 * 1024 // The chunk takes 4 s.
        entry()
        val address = java.net.URI(server.url("k"))
        repeat(4) {
            java.net.Socket("127.0.0.1", address.port).use { player ->
                player.getOutputStream().write("GET ${address.path} HTTP/1.1\r\n\r\n".toByteArray())
                assertEquals(4096, player.getInputStream().readNBytes(4096).size)
            }
            Thread.sleep(20)
        }
        assertEquals(listOf(0L), starts.toList())
    }

    @Test fun aPlayerHangingUpWhileItWaitsDropsItsDemand() {
        hang = true
        val e = entry()
        java.net.Socket("127.0.0.1", java.net.URI(server.url("k")).port).use { player ->
            val path = java.net.URI(server.url("k")).path
            player.getOutputStream().write("GET $path HTTP/1.1\r\n\r\n".toByteArray())
            awaitTrue("the player's request") { starts.isNotEmpty() }
            assertTrue(e.inUse())
        }
        awaitTrue("the demand is dropped") { !e.inUse() }
    }

    @Test fun unreachableServerFailsFastAndRecovers() {
        server.close()
        server = ScratchServer({ scratch }, ahead = 4L * chunk, waitMs = 20_000)
        val port = origin.address.port
        origin.stop(0)
        entry()
        val began = System.currentTimeMillis()
        get().use { r -> assertEquals(504, r.code) }
        assertTrue(System.currentTimeMillis() - began < 3_000, "took ${System.currentTimeMillis() - began} ms")
        val back = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0).apply {
            createContext("/f") { ex ->
                val rangeHeader = ex.requestHeaders.getFirst("Range")
                val from = if (rangeHeader != null) rangeHeader.removePrefix("bytes=").substringBefore('-').toInt() else 0
                ex.responseHeaders.add("Content-Range", "bytes $from-${content.size - 1}/${content.size}")
                ex.sendResponseHeaders(206, (content.size - from).toLong())
                ex.responseBody.write(content, from, content.size - from)
                ex.close()
            }
            start()
        }
        try {
            get().use { r -> assertContentEquals(content, r.body.bytes()) }
        } finally {
            back.stop(0)
        }
    }

    @Test fun deleteWaitsUntilNobodyHasItOpen() {
        val e = entry()
        val d = e.demand(0, Long.MAX_VALUE, Scratch.Priority.BUFFER)
        assertFalse(scratch.delete("k"))
        d.close()
        assertTrue(scratch.delete("k"))
        assertFalse(File(dir, "k").exists())
    }

    @Test fun playerHangingUpMidBodyLeavesTheServerUp() {
        val escaped = CopyOnWriteArrayList<Throwable>()
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> escaped += e }
        try {
            bytesPerSecond = 256 * 1024
            entry()
            repeat(3) {
                get().use { r -> r.body.byteStream().read(ByteArray(1000)) }
            }
            Thread.sleep(500)
            bytesPerSecond = Long.MAX_VALUE
            get(range = "bytes=1000-").use { r -> assertContentEquals(slice(1000), r.body.bytes()) }
            assertEquals(emptyList(), escaped.toList())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(before)
        }
    }

    @Test fun unknownKeyAndWrongTokenAre404() {
        get("nope").use { r -> assertEquals(404, r.code) }
        val base = server.url("k").substringBeforeLast('/').substringBeforeLast('/')
        val wrongToken = Request.Builder().url("$base/x/k").build()
        http.newCall(wrongToken).execute().use { r -> assertEquals(404, r.code) }
    }

    @Test fun contiguousCountsWholeChunksFromAPosition() {
        onDisk(2, 3)
        val e = entry()
        assertEquals(0, e.contiguous(0))
        assertEquals(2L * chunk - 10, e.contiguous(2L * chunk + 10))
        assertEquals(2L * chunk, e.bytes())
    }

    @Test fun readerReadsAWholeDownloadAcrossChunks() {
        entry().download()
        val e = scratch.entry("k")
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        e.reader().use { reader ->
            var pos = 0L
            while (pos < content.size) {
                val n = reader.read(pos, buf, 0, buf.size, 5_000)
                assertTrue(n > 0)
                out.write(buf, 0, n)
                pos += n
            }
        }
        assertContentEquals(content, out.toByteArray())
    }

    @Test fun bytesCountsAShortLastChunk() {
        File(onDisk(0, 2), "16").writeBytes(slice(16 * chunk))
        assertEquals(2L * chunk + 1234, entry().bytes())
    }

    @Test fun downloadWakesOncePerChunkNotPerRead() {
        bytesPerSecond = 1024 * 1024
        val e = entry()
        val progress = ArrayList<Long>()
        var waits = 0L
        val downloader = thread {
            e.download { bytes, _ -> progress += bytes }
            val threads = java.lang.management.ManagementFactory.getThreadMXBean()
            waits = threads.getThreadInfo(Thread.currentThread().threadId()).waitedCount
        }
        downloader.join(20_000)
        assertTrue(e.complete)
        assertEquals(progress.sorted().distinct(), progress)
        // 17 chunks arrive in 8 KB writes, about 130 of them.
        assertTrue(waits in 1..40, "waited $waits times")
    }

    @Test fun downloadIsCompleteOnlyWithEveryChunkInPlace() {
        entry().download()
        val names = File(dir, "k").list().orEmpty().toSet()
        assertEquals((0..16).map { "$it" }.toSet() + "length", names)
    }

    @Test fun failureToStoreAChunkFreesSpaceAndFetchesItAgain() {
        val e = entry()
        val blocker = File(dir, "k/3")
        File(blocker, "x").mkdirs()
        var asked = 0
        scratch.onStorageFull = {
            asked++
            blocker.deleteRecursively()
        }
        e.download()
        assertEquals(1, asked)
        reopen()
        entry()
        get().use { r -> assertContentEquals(content, r.body.bytes()) }
    }

    @Test fun failureToStoreAChunkFailsTheDownload() {
        val e = entry()
        File(dir, "k/3/x").mkdirs()
        assertFailsWith<StorageError> { e.download() }
        assertFalse(e.complete)
    }

    @Test fun deleteLeavesNothingBehind() {
        entry().download()
        assertTrue(scratch.delete("k"))
        assertEquals(emptyList(), dir.list().orEmpty().toList())
        assertEquals(0, entry().bytes())
    }

    @Test fun leftoverTrashIsHiddenAndRemovedAtStart() {
        onDisk(0)
        val trash = File(dir, ".deleting-old-1")
        File(trash, "sub").mkdirs()
        assertEquals(listOf("k"), scratch.keys())
        reopen()
        val deadline = System.currentTimeMillis() + 5_000
        while (trash.exists() && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertFalse(trash.exists())
        assertTrue(File(dir, "k/0").exists())
    }
}
