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
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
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
    private val answer = CountDownLatch(1)
    private val threads = Executors.newCachedThreadPool()
    private val web = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = threads
        createContext("/") { exchange ->
            asked.add(exchange.requestURI.path)
            if (exchange.requestURI.path != "/other") answer.await()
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
        answer.countDown()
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

        answer.countDown()
        withTimeout(10_000) { onScreen.join() }
        assertEquals(List(16) { i -> "/sent$i" }.toSet() + "/screen", asked.toSet())
        assertEquals(asked.toSet(), finished.toSet())
    }

    @Test fun aPosterThatScrollsIntoViewJoinsItsPrefetch() = runBlocking<Unit>(Dispatchers.Default) {
        App.platform = DesktopPlatform
        val dir = Files.createTempDirectory("images-test").toFile()
        val loader = ImageLoader.Builder(PlatformContext.INSTANCE)
            .serviceLoaderEnabled(false)
            .diskCache { DiskCache.Builder().directory(dir.toOkioPath()).build() }
            .components { add(imageFetcher()) }
            .build()
        val request = ImageRequest.Builder(PlatformContext.INSTANCE).data("http://127.0.0.1:${web.address.port}/poster").build()
        val prefetch = launch { loader.execute(request) }
        until { asked.size == 1 }
        val poster = launch { loader.execute(request) }
        delay(200)
        answer.countDown()
        withTimeout(10_000) { prefetch.join(); poster.join() }
        assertEquals(listOf("/poster"), asked.toList())
        loader.shutdown()
        dir.deleteRecursively()
    }

    @Test fun aServerThatStoppedAnsweringDoesNotHoldUpAnother() = runBlocking<Unit>(Dispatchers.Default) {
        val stuck = List(20) { i -> launch { code("/stuck$i") } }
        until { asked.size == 16 }
        for (job in stuck) job.cancel()
        assertEquals(200, withTimeout(5_000) { code("/other", host = "localhost") })
        answer.countDown()
    }

    @Test fun failedRequestsGiveTheirPlaceBack() = runBlocking<Unit>(Dispatchers.Default) {
        answer.countDown()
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
