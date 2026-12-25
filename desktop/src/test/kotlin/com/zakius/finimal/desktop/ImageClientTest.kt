package com.zakius.finimal.desktop

import coil3.ImageLoader
import coil3.PlatformContext
import coil3.disk.DiskCache
import coil3.network.NetworkRequest
import coil3.request.ImageRequest
import coil3.serviceLoaderEnabled
import com.sun.net.httpserver.HttpServer
import com.zakius.finimal.App
import com.zakius.finimal.ImageClient
import com.zakius.finimal.imageFetcher
import com.zakius.finimal.loadAhead
import com.zakius.finimal.prefetch
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okio.Path.Companion.toOkioPath

class ImageClientTest {
    private val asked = ConcurrentLinkedQueue<String>()
    private val answers = Semaphore(0)
    private val threads = Executors.newCachedThreadPool()
    private val web = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = threads
        createContext("/") { exchange ->
            asked.add(exchange.requestURI.path)
            if (exchange.requestURI.path != "/other") answers.acquire()
            if (exchange.requestURI.path.startsWith("/broken")) {
                exchange.close()
            } else {
                exchange.sendResponseHeaders(200, 2)
                exchange.responseBody.use { out -> out.write("ok".toByteArray()) }
            }
        }
        start()
    }
    private val http = OkHttpClient.Builder().dispatcher(Dispatcher().apply { maxRequestsPerHost = 64 }).build()
    private val client = ImageClient(http)

    @AfterTest fun cleanup() {
        answers.release(1_000)
        web.stop(0)
        threads.shutdown()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    private suspend fun code(path: String, host: String = "127.0.0.1") =
        client.executeRequest(NetworkRequest("http://$host:${web.address.port}$path")) { response -> response.code }

    private suspend fun until(condition: () -> Boolean) = withTimeout(10_000) { while (!condition()) delay(10) }

    @Test fun postersScrolledAwayAreNotAskedForAndThoseAlreadyAskedForRunToTheirEnd() = runBlocking<Unit>(Dispatchers.Default) {
        val finished = ConcurrentHashMap.newKeySet<String>()
        fun load(path: String) = launch {
            client.executeRequest(NetworkRequest("http://127.0.0.1:${web.address.port}$path")) { finished.add(path) }
        }
        val sent = List(16) { i -> load("/sent$i") }
        until { asked.size == 16 }
        val queued = List(200) { i -> load("/queued$i") }
        delay(200)
        for (job in queued) job.cancelAndJoin()
        for (job in sent) job.cancel()
        val onScreen = load("/screen")
        delay(200)
        assertEquals(16, asked.size, "cancelling a request that was sent must not make room for another")

        answers.release(1_000)
        withTimeout(10_000) { for (job in sent + onScreen) job.join() }
        assertEquals(List(16) { i -> "/sent$i" }.toSet() + "/screen", asked.toSet())
        assertEquals(asked.toSet(), finished.toSet())
    }

    private suspend fun withLoader(test: suspend (ImageLoader) -> Unit) {
        App.platform = DesktopPlatform
        val dir = Files.createTempDirectory("images-test").toFile()
        val loader = ImageLoader.Builder(PlatformContext.INSTANCE)
            .serviceLoaderEnabled(false)
            .diskCache { DiskCache.Builder().directory(dir.toOkioPath()).build() }
            .components { add(imageFetcher()) }
            .build()
        test(loader)
        loader.shutdown()
        dir.deleteRecursively()
    }

    private fun request(path: String) =
        ImageRequest.Builder(PlatformContext.INSTANCE).data("http://127.0.0.1:${web.address.port}$path")

    /** Scrolls 18 posters down while 16 other images hold every slot, then frees one slot at a time. */
    @Test fun postersOnScreenAreAskedForBeforePrefetches() = runBlocking<Unit>(Dispatchers.Default) { withLoader { loader ->
        val sent = List(16) { i -> launch { loader.execute(request("/sent$i").build()) } }
        until { asked.size == 16 }
        val last = MutableStateFlow(11)
        val prefetches = launch {
            loadAhead(last, count = 100, ahead = 18) { i ->
                loader.execute(request("/$i").prefetch().build())
            }
        }
        delay(300)
        // These wait for their own prefetches, which are cancelled once the posters count as on screen.
        val onScreen = (18..29).map { i -> launch { loader.execute(request("/$i").build()) } }
        delay(300)
        last.value = 29
        delay(300)
        assertEquals(16, asked.size)

        val wanted = (18..29).map { i -> "/$i" }
        while (!asked.containsAll(wanted)) {
            val before = asked.size
            answers.release()
            until { asked.size > before }
        }
        assertTrue(asked.size <= 16 + 12 + 1, "at most one prefetch goes first, but the order was ${asked.drop(16)}")
        answers.release(1_000)
        withTimeout(10_000) { for (job in sent + onScreen) job.join() }
        prefetches.cancelAndJoin()
    } }

    @Test fun aPosterThatScrollsIntoViewJoinsItsPrefetch() = runBlocking<Unit>(Dispatchers.Default) { withLoader { loader ->
        val request = request("/poster").build()
        val prefetch = launch { loader.execute(request) }
        until { asked.size == 1 }
        val poster = launch { loader.execute(request) }
        delay(200)
        answers.release(1_000)
        withTimeout(10_000) { prefetch.join(); poster.join() }
        assertEquals(listOf("/poster"), asked.toList())
    } }

    @Test fun aServerThatStoppedAnsweringDoesNotHoldUpAnother() = runBlocking<Unit>(Dispatchers.Default) {
        val stuck = List(20) { i -> launch { code("/stuck$i") } }
        until { asked.size == 16 }
        for (job in stuck) job.cancel()
        assertEquals(200, withTimeout(5_000) { code("/other", host = "localhost") })
        answers.release(1_000)
    }

    @Test fun failedRequestsGiveTheirPlaceBack() = runBlocking<Unit>(Dispatchers.Default) {
        answers.release(1_000)
        repeat(40) { i -> assertFails { withTimeout(10_000) { code("/broken$i") } } }
        assertEquals(200, withTimeout(10_000) { code("/fine") })
    }

    @Test fun onlyTheNextItemsAreLoadedAfterAJump() = runBlocking<Unit>(Dispatchers.Default) {
        val loading = ConcurrentHashMap.newKeySet<Int>()
        val last = MutableStateFlow(5)
        val prefetch = launch {
            loadAhead(last, count = 100, ahead = 3) { i ->
                loading.add(i)
                try {
                    awaitCancellation()
                } finally {
                    loading.remove(i)
                }
            }
        }
        suspend fun expect(vararg items: Int) = until { loading.toSet() == items.toSet() }
        expect(6, 7, 8)
        last.value = 7
        expect(8, 9, 10)
        last.value = 98
        expect(99)
        last.value = 7
        expect(8, 9, 10)
        prefetch.cancelAndJoin()
        assertEquals(emptySet(), loading.toSet(), "leaving the list stops its loads")
    }
}
