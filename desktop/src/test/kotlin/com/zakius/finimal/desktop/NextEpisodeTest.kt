package com.zakius.finimal.desktop

import com.sun.net.httpserver.HttpServer
import com.zakius.finimal.App
import com.zakius.finimal.AppCache
import com.zakius.finimal.KeyValueStore
import com.zakius.finimal.Platform
import com.zakius.finimal.fetchOpening
import com.zakius.finimal.reachesEnd
import finimal.core.Scratch
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.MediaProtocol
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaSourceType
import org.jellyfin.sdk.model.api.MediaStreamProtocol

class NextEpisodeTest {
    private val chunk = 4 * 1024 * 1024
    /** Ten chunks. The last one holds 100 bytes, less than an index takes. */
    private val size = 9L * chunk + 100
    @Volatile private var pauseMs = 0L
    @Volatile private var refuse = false
    @Volatile private var hungUp = false
    @Volatile private var metered = false

    private val origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool()
        createContext("/") { exchange ->
            if (refuse) {
                exchange.sendResponseHeaders(404, -1)
                exchange.close()
                return@createContext
            }
            val from = exchange.requestHeaders.getFirst("Range").removePrefix("bytes=").substringBefore('-').toLong()
            exchange.responseHeaders.add("Content-Range", "bytes $from-${size - 1}/$size")
            exchange.sendResponseHeaders(206, size - from)
            try {
                var left = size - from
                while (left > 0) {
                    val n = minOf(left, 64 * 1024L).toInt()
                    exchange.responseBody.write(ByteArray(n))
                    left -= n
                    if (pauseMs > 0) Thread.sleep(pauseMs)
                }
            } catch (e: IOException) {
                hungUp = true
            }
            exchange.close()
        }
        start()
    }
    private val dir = Files.createTempDirectory("next-episode-test").toFile()
    private val scratch = Scratch(dir, OkHttpClient())
    private val entry = scratch.entry("next").apply { source({ "http://127.0.0.1:${origin.address.port}/" }, size) }
    private val nextId = UUID.randomUUID().toString()

    @AfterTest fun stop() {
        AppCache.clear()
        scratch.close()
        origin.stop(0)
        dir.deleteRecursively()
    }

    private fun usePlatform() {
        val values = mutableMapOf<String, Any?>()
        App.platform = object : Platform by DesktopPlatform {
            override val isMetered get() = metered
            override val store = object : KeyValueStore {
                override fun get(key: String) = values[key]
                override fun keys() = values.keys.toSet()
                override fun edit(block: MutableMap<String, Any?>.() -> Unit) = values.block()
            }
        }
        val source = MediaSourceInfo(
            protocol = MediaProtocol.FILE, id = "s", type = MediaSourceType.DEFAULT, size = size, isRemote = false,
            readAtNativeFramerate = false, ignoreDts = false, ignoreIndex = false, genPtsInput = false,
            supportsTranscoding = false, supportsDirectStream = true, supportsDirectPlay = true, isInfiniteStream = false,
            requiresOpening = false, requiresClosing = false, requiresLooping = false, supportsProbing = false,
            transcodingSubProtocol = MediaStreamProtocol.HTTP, hasSegments = false,
        )
        AppCache.putItem(nextId, BaseItemDto(id = UUID.fromString(nextId), type = BaseItemKind.EPISODE, mediaSources = listOf(source)))
    }

    @Test fun theStartAndTheEndAreFetchedOnceTheEpisodeBeforeIsBuffered() = runBlocking {
        usePlatform()
        var buffered = false
        val fetch = launch { fetchOpening(nextId, scratch, { buffered }) { entry } }
        delay(1_500)
        assertEquals(-1, entry.length, "asked before the playing episode was buffered")
        buffered = true
        withTimeout(20_000) { fetch.join() }
        // Whole chunks: the first two, the short last one and the one before it.
        assertEquals(3L * chunk + 100, entry.bytes())
        assertEquals(2L * chunk, entry.contiguous(0))
        assertFalse(entry.inUse())
    }

    @Test fun leavingStopsTheFetch() = runBlocking {
        usePlatform()
        pauseMs = 50
        val fetch = launch(Dispatchers.Default) { fetchOpening(nextId, scratch, { true }) { entry } }
        withTimeout(10_000) { while (entry.contiguous(0) == 0L) delay(20) }
        fetch.cancelAndJoin()
        assertFalse(entry.inUse())
        withTimeout(5_000) { while (!hungUp) delay(20) }
    }

    @Test fun aNetworkThatBecomesMeteredStopsTheFetch() = runBlocking {
        usePlatform()
        pauseMs = 50
        val fetch = launch(Dispatchers.Default) { fetchOpening(nextId, scratch, { true }) { entry } }
        withTimeout(10_000) { while (entry.contiguous(0) == 0L) delay(20) }
        metered = true
        withTimeout(5_000) { fetch.join() }
        assertFalse(entry.inUse())
        withTimeout(5_000) { while (!hungUp) delay(20) }
    }

    @Test fun aRefusedFileIsGivenUp() = runBlocking {
        usePlatform()
        refuse = true
        withTimeout(30_000) { fetchOpening(nextId, scratch, { true }) { entry } }
        assertFalse(entry.inUse())
    }

    @Test fun anEntryEvictedBeforeTheFetchIsSkipped() = runBlocking {
        usePlatform()
        withTimeout(10_000) { fetchOpening(nextId, scratch, { true }) { entry.also { scratch.delete("next") } } }
        assertEquals(-1, entry.length)
    }

    @Test fun aMeteredNetworkIsLeftAlone() = runBlocking {
        metered = true
        usePlatform()
        withTimeout(10_000) { fetchOpening(nextId, scratch, { true }) { entry } }
        assertEquals(-1, entry.length)
    }

    @Test fun anEpisodeIsBufferedWhenNothingIsMissingFromItsPositionOn() = runBlocking {
        entry.demand(4L * chunk, Long.MAX_VALUE, Scratch.Priority.BUFFER).use {
            withTimeout(20_000) { while (entry.bytes() < 5L * chunk + 100) delay(20) }
        }
        assertTrue(entry.reachesEnd(0.5, 0))
        assertFalse(entry.reachesEnd(0.5, 2L * chunk), "the margin reaches a missing chunk")
        assertFalse(entry.reachesEnd(0.1, 0))
        assertTrue(entry.reachesEnd(1.0, 0))
    }
}
