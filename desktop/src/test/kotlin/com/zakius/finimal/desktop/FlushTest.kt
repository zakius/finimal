package com.zakius.finimal.desktop

import com.sun.net.httpserver.HttpServer
import com.zakius.finimal.Account
import com.zakius.finimal.App
import com.zakius.finimal.Downloads
import com.zakius.finimal.KeyValueStore
import com.zakius.finimal.Platform
import com.zakius.finimal.Server
import com.zakius.finimal.unreachable
import finimal.core.PlayState
import java.io.File
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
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
    @Volatile private var hangUp = false
    @Volatile private var currentNetwork = "wifi"
    private val origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool()
        createContext("/") { exchange ->
            if (exchange.requestMethod == "GET") {
                asks += exchange.requestURI.toString().replace("-", "")
                asked.countDown()
                answer.await(20, TimeUnit.SECONDS)
            }
            // A failed request ends a flush and keeps its entries. Hanging up is an unreachable server to the app.
            if (!hangUp) {
                exchange.sendResponseHeaders(500, 5)
                exchange.responseBody.write("error".toByteArray())
            }
            exchange.close()
        }
        start()
    }

    @AfterTest fun stop() {
        answer.countDown()
        origin.stop(0)
    }

    private fun usePlatform(dir: File, downloads: Downloads? = null) {
        val values = java.util.concurrent.ConcurrentHashMap<String, Any>()
        App.platform = object : Platform by DesktopPlatform {
            override val appFiles = dir
            override val appCache = dir
            override val downloads = downloads
            override fun configure(options: JellyfinOptions.Builder) { options.deviceInfo = DeviceInfo("test", "test") }
            override fun scheduleHousekeeping() {}
            override val network get() = currentNetwork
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

    @Test fun changesMadeWhileTheServerIsUnreachableFailTogetherAndStayPending() = runBlocking {
        val dir = Files.createTempDirectory("flush-test").toFile()
        usePlatform(dir)
        hangUp = true
        try {
            val server = Server()
            val ids = List(3) { UUID.randomUUID().toString() }
            val marks = mutableListOf(async(Dispatchers.IO) { server.setPlayed(listOf(ids[0]), true) })
            assertTrue(asked.await(10, TimeUnit.SECONDS))
            for (id in ids.drop(1)) marks += async(Dispatchers.IO) { server.setPlayed(listOf(id), true) }
            while (App.pending.all().size < 3) delay(10)
            val list = async(Dispatchers.IO) { server.flush() }
            delay(500) // All of them now wait for the first flush.
            answer.countDown()
            marks.awaitAll()
            assertTrue(unreachable(list.await()!!))
            assertFalse(asks.any { ask -> ids[1].replace("-", "") in ask || ids[2].replace("-", "") in ask }, "a waiting flush asked the dead server again")
            assertEquals(ids.toSet(), App.pending.all().keys)

            hangUp = false
            val later = UUID.randomUUID().toString()
            server.setPlayed(listOf(later), true)
            for (id in ids + later) assertTrue(id.replace("-", "") in asks.last(), "the next flush asks about everything pending")
        } finally {
            dir.deleteRecursively()
        }
        Unit
    }

    @Test fun aRetryOnANewNetworkTriesTheServerItself() = runBlocking {
        val dir = Files.createTempDirectory("flush-test").toFile()
        usePlatform(dir)
        hangUp = true
        try {
            val server = Server()
            App.pending.put(UUID.randomUUID().toString(), PlayState(5, played = false, lastPlayedMs = 1))
            val running = async(Dispatchers.IO) { server.flush() }
            assertTrue(asked.await(10, TimeUnit.SECONDS))
            currentNetwork = "mobile"
            val retry = async(Dispatchers.IO) { server.flush() }
            delay(500)
            assertEquals(1, asks.size)
            answer.countDown()
            running.await()
            retry.await()
            assertEquals(2, asks.size, "the retry asked the server instead of taking the old network's failure")
        } finally {
            dir.deleteRecursively()
        }
        Unit
    }

    @Test fun anErrorFromTheServerLeavesNoConnectionInUse() = runBlocking {
        val dir = Files.createTempDirectory("flush-test").toFile()
        usePlatform(dir)
        answer.countDown()
        val pool = App.http.connectionPool
        fun inUse() = pool.connectionCount() - pool.idleConnectionCount()
        try {
            val server = Server()
            App.pending.put(UUID.randomUUID().toString(), PlayState(5, played = false, lastPlayedMs = 1))
            val before = inUse()
            server.flush()
            assertEquals(1, asks.size)
            assertTrue(inUse() <= before, "the failed request still holds its connection")
        } finally {
            dir.deleteRecursively()
        }
        Unit
    }

    @Test fun aFlushForAnotherAccountTriesTheServerItself() = triesTheServerAfter { it.copy(userId = UUID.randomUUID().toString(), token = "other") }

    @Test fun aFlushAfterLoggingInAgainTriesTheServerItself() = triesTheServerAfter { it.copy(token = "new") }

    /** While a flush waits for an unreachable server, [login] takes over and its own flush queues up. */
    private fun triesTheServerAfter(login: (Account) -> Account) = runBlocking {
        val dir = Files.createTempDirectory("flush-test").toFile()
        usePlatform(dir)
        hangUp = true
        try {
            val server = Server()
            App.pending.put(UUID.randomUUID().toString(), PlayState(5, played = false, lastPlayedMs = 1))
            val running = async(Dispatchers.IO) { server.flush() }
            assertTrue(asked.await(10, TimeUnit.SECONDS))
            server.expire()
            server.switchTo(login(App.prefs.accounts().last()))
            val pending = UUID.randomUUID().toString()
            App.pending.put(pending, PlayState(5, played = false, lastPlayedMs = 1))
            val queued = async(Dispatchers.IO) { server.flush() }
            delay(500)
            answer.countDown()
            running.await()
            queued.await()
            assertTrue(pending.replace("-", "") in asks.last(), "the queued flush asked the server")
        } finally {
            dir.deleteRecursively()
        }
        Unit
    }

    @Test fun rowsChangeOnceTheStatesAreSavedAndBeforeTheDownloadRecordsAre() = runBlocking {
        val dir = Files.createTempDirectory("flush-test").toFile()
        val ids = List(3) { UUID.randomUUID().toString() }
        var changesBefore = 0
        val remembered = mutableListOf<String>()
        // Stands in for Android's downloads, which write one synced file per remembered state.
        val downloads = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Downloads::class.java)) { _, method, args ->
            check(method.name == "rememberState")
            assertEquals(changesBefore + 1, App.localChangesCount, "the rows were told before the records are written")
            val saved = dir.listFiles()!!.single { it.name.startsWith("pending-") }.readText()
            for (id in ids) assertTrue(id in saved, "the states were saved before the rows were told")
            remembered += args[0] as String
            null
        } as Downloads
        usePlatform(dir, downloads)
        answer.countDown()
        try {
            changesBefore = App.localChangesCount
            Server().setPlayed(ids, true)
            assertEquals(ids, remembered)
        } finally {
            dir.deleteRecursively()
        }
        Unit
    }

    @Test fun aSecondRefusedRequestKeepsTheNameTheLoginShows() {
        val dir = Files.createTempDirectory("flush-test").toFile()
        usePlatform(dir)
        try {
            val server = Server()
            server.expire()
            server.expire()
            assertEquals("Viewer", App.expiredUserName)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun twoRequestsRefusedAtOnceKeepTheNameTheLoginShows() {
        val dir = Files.createTempDirectory("flush-test").toFile()
        usePlatform(dir)
        try {
            val server = Server()
            val second = Thread { server.expire() }
            synchronized(App) {
                second.start()
                while (second.state != Thread.State.BLOCKED) Thread.sleep(1)
                server.expire()
            }
            second.join()
            assertEquals("Viewer", App.expiredUserName)
        } finally {
            dir.deleteRecursively()
        }
    }
}
