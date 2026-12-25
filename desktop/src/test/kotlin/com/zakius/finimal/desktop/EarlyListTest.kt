@file:OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)

package com.zakius.finimal.desktop

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.scene.ComposeScene
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import com.sun.net.httpserver.HttpServer
import com.zakius.finimal.App
import com.zakius.finimal.AppCache
import com.zakius.finimal.KeyValueStore
import com.zakius.finimal.ListSnapshots
import com.zakius.finimal.Platform
import com.zakius.finimal.Root
import com.zakius.finimal.Screen
import com.zakius.finimal.Theme
import com.zakius.finimal.toPlayState
import com.zakius.finimal.withStates
import finimal.core.PlayState
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import org.jellyfin.sdk.JellyfinOptions
import org.jellyfin.sdk.api.client.util.ApiSerializer
import org.jellyfin.sdk.model.DeviceInfo
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemDtoQueryResult
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.UserItemDataDto

/** Opens a season for the first time while play states wait to be pushed, on the real screen against a fake server. */
class EarlyListTest {
    private val seriesId = UUID.randomUUID().toString()
    private val seasonId = UUID.randomUUID().toString()
    private val ids = List(30) { UUID.randomUUID() }
    private val push = CountDownLatch(1)
    private val firstList = CountDownLatch(1)
    private val secondList = CountDownLatch(1)
    @Volatile private var firstListDate: LocalDateTime? = null
    private val lists = AtomicInteger()
    private val pushes = AtomicInteger()
    @Volatile private var pushStatus = 200
    @Volatile private var firstListStatus = 200
    private val values = ConcurrentHashMap<String, Any>()
    private val dir = Files.createTempDirectory("early-list-test").toFile()
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private fun answer(played: Boolean, date: LocalDateTime? = null): ByteArray {
        val items = ids.mapIndexed { i, id ->
            BaseItemDto(
                id = id, type = BaseItemKind.EPISODE, name = "Episode", indexNumber = i + 1, parentIndexNumber = 1,
                userData = UserItemDataDto(
                    playbackPositionTicks = 0, playCount = 0, isFavorite = false, played = played, key = "", itemId = id,
                    lastPlayedDate = if (played) LocalDateTime.now() else date,
                ),
            )
        }
        return ApiSerializer.encodeRequestBody(BaseItemDtoQueryResult(items = items, totalRecordCount = items.size, startIndex = 0))!!.toByteArray()
    }

    private val web = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool { task -> Thread(task).apply { isDaemon = true } }
        createContext("/") { exchange ->
            val path = exchange.requestURI.path
            var status = 200
            var body = ByteArray(0)
            when {
                path.endsWith("/Episodes") -> if (lists.incrementAndGet() == 1) {
                    status = firstListStatus
                    body = answer(played = false, firstListDate)
                    if (firstListDate != null) firstList.await(20, TimeUnit.SECONDS)
                } else {
                    secondList.await(20, TimeUnit.SECONDS)
                    body = answer(played = true)
                }
                path.endsWith("/UserData") -> {
                    pushes.incrementAndGet()
                    push.await(20, TimeUnit.SECONDS)
                    status = pushStatus
                    body = ApiSerializer.json.encodeToString(UserItemDataDto(
                        playbackPositionTicks = 0, playCount = 0, isFavorite = false, played = true, key = "", itemId = ids[0],
                    )).toByteArray()
                }
                else -> body = answer(played = false)
            }
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, body.size.toLong())
            exchange.responseBody.use { out -> out.write(body) }
        }
        start()
    }

    private val owners = ArrayList<SemanticsOwner>()
    private val recomposer = FrameRecomposer(Dispatchers.Swing) {}
    private var scene: ComposeScene? = null

    private fun ui(action: () -> Unit) = SwingUtilities.invokeAndWait(action)

    @BeforeTest fun usePlatform() {
        App.platform = object : Platform by DesktopPlatform {
            override val appFiles = dir
            override val appCache = dir
            override val scope = appScope
            override val isMetered = true // No prefetches among the counted requests.
            override fun prefetchImages(urls: List<String>, diskOnly: Boolean) {}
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
    }

    private fun open(pending: Int) {
        // App.prefs and App.server may already be bound to another test's store.
        App.prefs.login("http://127.0.0.1:${web.address.port}", "token", UUID.randomUUID().toString(), "Viewer")
        App.server.switchTo(App.prefs.accounts().first { it.userId == App.prefs.userId })
        App.server.api.update(baseUrl = App.prefs.baseUrl)
        App.pending.putAll(ids.take(pending).associate { it.toString() to PlayState(0, played = true, lastPlayedMs = System.currentTimeMillis()) })
        ui {
            val opened = CanvasLayersComposeScene(
                recomposer, Density(1f), size = IntSize(800, 3000),
                platformContext = object : PlatformContext by PlatformContext.Empty() {
                    override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
                        override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) { owners += semanticsOwner }
                        override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) { owners -= semanticsOwner }
                        override fun onSemanticsChange(semanticsOwner: SemanticsOwner) {}
                        override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) {}
                    }
                },
            )
            scene = opened
            opened.setContent { Theme { Root(false, {}, listOf(Screen.Season(seriesId, seasonId, "Season 1"))) { _, _, _ -> } } }
        }
    }

    @AfterTest fun stop() {
        push.countDown()
        firstList.countDown()
        secondList.countDown()
        ui { scene?.close() }
        web.stop(0)
        // A list is saved after it shows; a save still running would land in the next test's folder.
        runBlocking { appScope.coroutineContext.job.cancelAndJoin() }
        dir.deleteRecursively()
    }

    private fun texts(): List<String> {
        val out = ArrayList<String>()
        fun walk(node: SemanticsNode) {
            node.config.getOrNull(SemanticsProperties.Text)?.forEach { text -> out += text.text }
            node.children.forEach(::walk)
        }
        ui {
            recomposer.performFrame(System.nanoTime())
            scene?.measureAndLayout()
            owners.toList().forEach { owner -> walk(owner.rootSemanticsNode) }
        }
        return out
    }

    /** Draws frames until [done] holds for the texts on screen; [always] must hold in every frame on the way. */
    private fun waitFor(what: String, always: (List<String>) -> Boolean = { true }, done: (List<String>) -> Boolean) {
        val end = System.nanoTime() + 15_000_000_000
        while (true) {
            val now = texts()
            assertTrue(always(now), "while waiting for $what: $now")
            if (done(now)) return
            assertTrue(System.nanoTime() < end, "no $what: $now")
            Thread.sleep(5)
        }
    }

    private fun rows(texts: List<String>) = texts.count { text -> text.endsWith(". Episode") }
    private fun played(texts: List<String>) = texts.count { text -> "✓ played" in text }
    private val cached get() = AppCache.getList(AppCache.listKey(seasonId))
    private val saved get() = ListSnapshots.read(AppCache.listKey(seasonId))

    @Test fun aListShowsBesideALongPushAndNeverFallsBackToTheOldState() {
        open(pending = 25)
        waitFor("rows during the push") { rows(it) > 0 }
        assertTrue(texts().any { "not synced" in it })
        val shownPlayed = played(texts())
        assertTrue(shownPlayed > 0)
        assertNull(cached, "the early list is not cached")
        assertNull(saved, "the early list is not saved")

        push.countDown()
        waitFor("the second fetch", always = { played(it) == shownPlayed }) { lists.get() == 2 && App.pending.isEmpty() }
        waitFor("the synced rows", always = { played(it) == shownPlayed }) { now -> now.none { "not synced" in it } }
        assertNull(cached)

        secondList.countDown()
        waitFor("the final list", always = { played(it) >= shownPlayed }) { cached?.fromNetwork == true }
        assertEquals(true, cached?.items?.all { it.userData?.played == true })
        waitFor("the final list on disk") { saved != null }
        assertEquals(cached?.items, saved?.items)
        assertEquals(2, lists.get())
    }

    /** A playback start dates the item on the server, then its pending state here again ([Server.reportStart]). */
    @Test fun aStateDatedAgainDuringTheEarlyFetchStaysOnItsRow() {
        firstListDate = LocalDateTime.now().plusMinutes(1)
        open(pending = 25)
        waitFor("the early fetch and the push") { lists.get() == 1 && pushes.get() > 0 }
        for ((id, state) in App.pending.all()) App.pending.replace(id, state, state.copy(lastPlayedMs = state.lastPlayedMs!! + 120_000))
        firstList.countDown()
        waitFor("rows during the push") { rows(it) > 0 }
        val shownPlayed = played(texts())
        assertTrue(shownPlayed > 0)

        App.pending.confirmAll(App.pending.all()) // The flush that pushed the new dates.
        push.countDown()
        waitFor("the second fetch", always = { played(it) == shownPlayed }) { lists.get() == 2 }
        App.bumpLocalChanges()
        repeat(50) { assertEquals(shownPlayed, played(texts())) }
    }

    @Test fun aNewerServerStateIsNotCoveredByAnOlderPendingOne() {
        val date = LocalDateTime.of(2024, 1, 1, 0, 0)
        fun item(playedDate: LocalDateTime?) = UUID.randomUUID().let { id ->
            BaseItemDto(id = id, type = BaseItemKind.EPISODE, userData = UserItemDataDto(
                playbackPositionTicks = 5, playCount = 0, isFavorite = false, played = false, key = "", itemId = id, lastPlayedDate = playedDate,
            ))
        }
        val list = listOf(item(date), item(date.plusDays(2)), item(null), item(date))
        val local = PlayState(7, played = true, lastPlayedMs = date.plusDays(1).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
        val laid = withStates(list, list.take(3).associate { it.id.toString() to local })
        assertEquals(listOf(local, list[1].userData.toPlayState(), local, list[3].userData.toPlayState()), laid.map { it.userData.toPlayState() })
    }

    @Test fun anEmptyQueueCostsNoExtraRequest() {
        open(pending = 0)
        waitFor("the list") { cached?.fromNetwork == true }
        repeat(50) { texts() }
        assertEquals(1, lists.get())
    }

    @Test fun aShortQueueCostsNoExtraRequest() {
        open(pending = 3)
        waitFor("the push") { pushes.get() > 0 }
        repeat(50) { texts(); Thread.sleep(5) }
        assertEquals(0, lists.get(), "the list waits for the push")
        push.countDown()
        waitFor("the list") { cached?.fromNetwork == true }
        assertEquals(1, lists.get())
    }

    @Test fun aFailedPushKeepsTheEarlyListAndTheQueue() {
        pushStatus = 500
        open(pending = 25)
        waitFor("rows during the push") { rows(it) > 0 }
        push.countDown()
        secondList.countDown()
        waitFor("the final list", always = { rows(it) > 0 }) { cached?.fromNetwork == true }
        assertEquals(25, App.pending.all().size)
        assertTrue(texts().any { "not synced" in it })
    }

    @Test fun anUnreachableServerLeavesTheEarlyListUpUnderTheReason() {
        open(pending = 25)
        waitFor("rows during the push") { rows(it) > 0 }
        web.stop(0)
        push.countDown()
        waitFor("the reason", always = { rows(it) > 0 }) { now -> now.any { "Showing the last list" in it } }
        assertNull(cached)
        assertEquals(25, App.pending.all().size)
    }

    @Test fun aRejectedEarlyFetchDoesNotEndTheSession() {
        firstListStatus = 401
        open(pending = 25)
        waitFor("the early fetch") { lists.get() == 1 }
        repeat(50) { texts(); Thread.sleep(5) }
        assertFalse(App.sessionExpired)
        push.countDown()
        secondList.countDown()
        waitFor("the final list") { cached?.fromNetwork == true }
    }

    @Test fun switchingAccountsBetweenTheFetchesDropsTheEarlyList() {
        open(pending = 25)
        waitFor("rows during the push") { rows(it) > 0 }
        val other = App.prefs.accounts().first { it.userId == App.prefs.userId }.copy(userId = UUID.randomUUID().toString(), token = "other")
        val firstKey = AppCache.listKey(seasonId)
        ui {
            scene?.close() // As Root does: a switch replaces every screen.
            scene = null
            App.server.switchTo(other)
        }
        push.countDown()
        secondList.countDown()
        Thread.sleep(500)
        assertNull(AppCache.getList(firstKey))
        assertNull(cached)
        assertEquals(1, lists.get(), "a screen that is gone fetches nothing more")
    }
}
