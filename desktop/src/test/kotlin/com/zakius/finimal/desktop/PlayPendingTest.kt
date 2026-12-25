package com.zakius.finimal.desktop

import com.sun.net.httpserver.HttpServer
import com.zakius.finimal.App
import com.zakius.finimal.KeyValueStore
import com.zakius.finimal.Platform
import com.zakius.finimal.Server
import com.zakius.finimal.toPlayState
import com.zakius.finimal.unreachable
import finimal.core.PlayState
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.jellyfin.sdk.JellyfinOptions
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.model.DeviceInfo
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemDtoQueryResult
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.UserItemDataDto

/** Playing an item whose own play state is still in the queue, while a flush of the queue runs. */
class PlayPendingTest {
    private val ids = List(6) { UUID.randomUUID().toString() }
    /** What the server holds for every item. */
    @Volatile private var serverState = PlayState(100, played = false, lastPlayedMs = 1_000_000)
    @Volatile private var status = 200
    @Volatile private var hangUpOnPush = false
    @Volatile private var onListAnswer = {}
    /** A flush pushes four items at a time, in no fixed order. */
    private val pushing = CountDownLatch(4)
    private val started = CopyOnWriteArrayList<String>()
    private val finishPushes = CountDownLatch(1)
    private val pushed = CopyOnWriteArrayList<String>()

    private fun item(id: String) = BaseItemDto(
        id = UUID.fromString(id),
        type = BaseItemKind.EPISODE,
        userData = UserItemDataDto(
            playbackPositionTicks = serverState.positionTicks, played = serverState.played, playCount = 0, isFavorite = false, key = id, itemId = UUID.fromString(id),
            lastPlayedDate = LocalDateTime.ofInstant(Instant.ofEpochMilli(serverState.lastPlayedMs!!), ZoneId.systemDefault()),
        ),
    )

    private val origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool()
        createContext("/") { exchange ->
            val url = exchange.requestURI.toString().replace("-", "")
            val asked = ids.filter { id -> id.replace("-", "") in url }
            if (url.endsWith("/Sessions/Playing")) {
                // Jellyfin dates an unplayed item on arrival and keeps its position.
                serverState = serverState.copy(lastPlayedMs = System.currentTimeMillis())
                exchange.sendResponseHeaders(204, -1)
                exchange.close()
                return@createContext
            }
            val body: String
            if (exchange.requestMethod == "POST") {
                started += asked
                pushing.countDown()
                finishPushes.await(20, TimeUnit.SECONDS)
                if (!hangUpOnPush) pushed += asked
                body = Json.encodeToString(item(asked.single()).userData)
            } else if ("ids=" in url) {
                body = Json.encodeToString(BaseItemDtoQueryResult(items = asked.map(::item), totalRecordCount = asked.size, startIndex = 0))
                if (asked.size == 1) onListAnswer()
            } else {
                body = Json.encodeToString(item(asked.single()))
            }
            if (exchange.requestMethod != "POST" || !hangUpOnPush) {
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, body.toByteArray().size.toLong())
                exchange.responseBody.write(body.toByteArray())
            }
            exchange.close()
        }
        start()
    }
    private val dir = Files.createTempDirectory("play-pending-test").toFile()

    init {
        val values = ConcurrentHashMap<String, Any>()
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
        App.prefs.login("http://127.0.0.1:${origin.address.port}", "token", UUID.randomUUID().toString(), "Viewer")
    }

    @AfterTest fun stop() {
        finishPushes.countDown()
        origin.stop(0)
        dir.deleteRecursively()
    }

    private val local = PlayState(500, played = false, lastPlayedMs = 2_000_000)
    private fun queueAll() = App.pending.putAll(ids.associateWith { local })

    /** An item the flush hasn't got to. Playing one whose own push is out waits for that push. */
    private fun stillQueued(): String {
        assertTrue(pushing.await(10, TimeUnit.SECONDS))
        return ids.first { it !in started }
    }

    @Test fun playStartsFromTheLocalStateWithoutWaitingForTheQueue() = runBlocking {
        val server = Server()
        queueAll()
        val flush = async(Dispatchers.IO) { server.flush() }
        val played = stillQueued()
        val item = withTimeout(10_000) { server.item(played, unsynced = true) }
        assertEquals(local, item.userData.toPlayState(), "not the server's older state, which a push may confirm away any moment")
        assertEquals(local, App.pending.get(played))
        finishPushes.countDown()
        assertNull(flush.await()?.stackTraceToString())
        assertEquals(ids.toSet(), pushed.toSet())
        assertTrue(App.pending.isEmpty())
    }

    @Test fun aStartReportDoesNotMakeTheQueueDropTheStateThePlayerStartedFrom() = runBlocking {
        val server = Server()
        val id = ids.first()
        App.pending.put(id, local)
        finishPushes.countDown()
        server.reportStart(id, "source", local.positionTicks, transcoding = false, playSession = "s")
        val waiting = App.pending.get(id)!!
        assertEquals(local, waiting.copy(lastPlayedMs = local.lastPlayedMs))
        assertTrue(waiting.lastPlayedMs!! > serverState.lastPlayedMs!!, "the start report reached the server and looks older than the local state")
        assertNull(server.flush()?.stackTraceToString())
        assertEquals(listOf(id), pushed.toList())
        assertTrue(App.pending.isEmpty())
    }

    @Test fun aNewerServerStateWinsAndIsNotOverwritten() = runBlocking {
        val server = Server()
        queueAll()
        val flush = async(Dispatchers.IO) { server.flush() }
        val played = stillQueued()
        serverState = PlayState(900, played = false, lastPlayedMs = 3_000_000)
        val item = withTimeout(10_000) { server.item(played, unsynced = true) }
        assertEquals(serverState, item.userData.toPlayState())
        assertNull(App.pending.get(played))
        finishPushes.countDown()
        flush.await()
        assertFalse(played in pushed, "the flush pushed the older state over the server's")
    }

    @Test fun anItemBeingPushedWaitsForItsOwnPush() = runBlocking {
        val server = Server()
        queueAll()
        val flush = async(Dispatchers.IO) { server.flush() }
        assertTrue(pushing.await(10, TimeUnit.SECONDS))
        val item = async(Dispatchers.IO) { server.item(started.first(), unsynced = true) }
        delay(300)
        assertFalse(item.isCompleted)
        finishPushes.countDown()
        assertEquals(local, withTimeout(10_000) { item.await() }.userData.toPlayState())
        assertNull(flush.await()?.stackTraceToString())
    }

    @Test fun playStartsWhenTheFlushIsCutOff() = runBlocking {
        val server = Server()
        hangUpOnPush = true
        queueAll()
        val flush = async(Dispatchers.IO) { server.flush() }
        val played = stillQueued()
        finishPushes.countDown()
        val item = withTimeout(10_000) { server.item(played, unsynced = true) }
        assertEquals(local, item.userData.toPlayState())
        assertTrue(unreachable(flush.await()!!))
        assertEquals(ids.toSet(), App.pending.all().keys)
    }

    @Test fun aRejectedTokenKeepsTheStateAndTheNameToLogInWith() = runBlocking {
        val server = Server()
        queueAll()
        val played = ids.last()
        val pending = App.pending
        status = 401
        assertEquals(401, assertFailsWith<InvalidStatusException> { server.item(played, unsynced = true) }.status)
        assertEquals(local, pending.get(played))
        // The flush and the player both end the session.
        server.flush()
        server.expire()
        assertEquals("Viewer", App.expiredUserName)
        assertEquals(ids.toSet(), pending.all().keys)
    }

    @Test fun switchingAccountsWhilePlayLoadsLeavesTheOtherAccountsStateAlone() = runBlocking {
        val server = Server()
        queueAll()
        val played = ids.last()
        val first = App.pending
        val other = App.prefs.accounts().last().copy(userId = UUID.randomUUID().toString(), token = "other")
        serverState = PlayState(900, played = false, lastPlayedMs = 3_000_000)
        onListAnswer = {
            server.switchTo(other)
            App.pending.put(played, local)
        }
        server.item(played, unsynced = true)
        assertNull(first.get(played), "the server's state was newer for the account that pressed Play")
        assertEquals(local, App.pending.get(played))
    }
}
