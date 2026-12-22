package com.zakius.finimal.desktop

import com.sun.net.httpserver.HttpServer
import com.zakius.finimal.App
import com.zakius.finimal.KeyValueStore
import com.zakius.finimal.Platform
import com.zakius.finimal.Server
import finimal.core.PlayState
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.jellyfin.sdk.JellyfinOptions
import org.jellyfin.sdk.model.DeviceInfo

class FlushTest {
    private val asked = CountDownLatch(1)
    private val answer = CountDownLatch(1)
    private val asks = CopyOnWriteArrayList<String>()
    private val origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool()
        createContext("/") { exchange ->
            if (exchange.requestMethod == "GET") {
                asks += exchange.requestURI.toString().replace("-", "")
                asked.countDown()
                answer.await(20, TimeUnit.SECONDS)
            }
            // A failed request ends a flush and keeps its entries.
            exchange.sendResponseHeaders(500, -1)
            exchange.close()
        }
        start()
    }

    @AfterTest fun stop() {
        answer.countDown()
        origin.stop(0)
    }

    private fun usePlatform(dir: File) {
        val values = java.util.concurrent.ConcurrentHashMap<String, Any>()
        App.platform = object : Platform by DesktopPlatform {
            override val appFiles = dir
            override val appCache = dir
            override fun configure(options: JellyfinOptions.Builder) { options.deviceInfo = DeviceInfo("test", "test") }
            override fun scheduleHousekeeping() {}
            override val store = object : KeyValueStore {
                override fun get(key: String) = values[key]
                override fun keys() = values.keys.toSet()
                override fun edit(block: MutableMap<String, Any?>.() -> Unit) {
                    for ((k, v) in LinkedHashMap<String, Any?>().apply(block)) if (v == null) values.remove(k) else values[k] = v
                }
            }
        }
        // App.prefs may already be bound to another test's store.
        App.prefs.login("http://127.0.0.1:${origin.address.port}", "token", UUID.randomUUID().toString(), "Viewer")
    }

    @Test fun aFlushAfterSwitchingAccountsPushesTheNewAccountsStates() = runBlocking {
        val dir = Files.createTempDirectory("flush-test").toFile()
        usePlatform(dir)
        try {
            val server = Server()
            val first = App.prefs.accounts().last()
            val other = first.copy(userId = UUID.randomUUID().toString(), token = "other")
            App.pending.put(UUID.randomUUID().toString(), PlayState(5, played = false, lastPlayedMs = 1))
            val running = async(Dispatchers.IO) { server.flush() }
            assertTrue(asked.await(10, TimeUnit.SECONDS))
            server.switchTo(other)
            val pending = UUID.randomUUID().toString()
            App.pending.put(pending, PlayState(5, played = false, lastPlayedMs = 1))
            val afterSwitch = async(start = CoroutineStart.UNDISPATCHED) { server.flush() }
            answer.countDown()
            running.await()
            afterSwitch.await()
            assertTrue(pending.replace("-", "") in asks.last(), "the second flush asked about the new account's item")
        } finally {
            dir.deleteRecursively()
        }
        Unit
    }

    @Test fun aFlushAfterLeavingThePlayerWaitsForTheStopThatIsStillBeingSaved() = runBlocking {
        val dir = Files.createTempDirectory("flush-test").toFile()
        usePlatform(dir)
        val server = Server()
        val saveStop = CountDownLatch(1)
        try {
            App.pending.put(UUID.randomUUID().toString(), PlayState(5, played = false, lastPlayedMs = 1))
            val running = async(Dispatchers.IO) { server.flush() }
            assertTrue(asked.await(10, TimeUnit.SECONDS))
            // The first flush has read what is pending. Now the disk is busy while the player closes.
            launch(App.disk) { saveStop.await(20, TimeUnit.SECONDS) }
            val stopped = UUID.randomUUID().toString()
            server.reportStop(stopped, "source", 600_000_000L, 6_000_000_000L, serverPlayed = false, idle = false, playSession = "s")
            // Undispatched, so it has joined or not before the first flush may end.
            val afterStop = async(start = CoroutineStart.UNDISPATCHED) { server.flush() }
            answer.countDown()
            running.await()
            delay(500)
            assertFalse(afterStop.isCompleted, "joined the flush that had missed the stop")
            saveStop.countDown()
            afterStop.await()
            assertTrue(stopped.replace("-", "") in asks.last(), "the second flush asked about the stopped item")
        } finally {
            saveStop.countDown()
            dir.deleteRecursively()
        }
        Unit
    }
}
