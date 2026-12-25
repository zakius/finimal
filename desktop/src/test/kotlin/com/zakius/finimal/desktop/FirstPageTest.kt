@file:OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)

package com.zakius.finimal.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.scene.CanvasLayersComposeScene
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
import com.zakius.finimal.LibraryScreen
import com.zakius.finimal.ListAnswer
import com.zakius.finimal.ListSnapshots
import com.zakius.finimal.LocalShown
import com.zakius.finimal.Platform
import com.zakius.finimal.Screen
import com.zakius.finimal.Sort
import com.zakius.finimal.Theme
import finimal.core.PlayState
import finimal.core.catching
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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

/** What a library's grid shows while the server is still answering. */
class FirstPageTest {
    private val library = UUID.randomUUID().toString()
    private val films = List(300) { i ->
        BaseItemDto(id = UUID(1, i.toLong()), type = BaseItemKind.MOVIE, name = "Film ${1000 + i}", sortName = "film ${1000 + i}",
            dateCreated = LocalDateTime.of(2020, 1, 1, 0, 0).plusDays(i.toLong()))
    }

    /** An answer the server holds back until [release]. */
    private class Held(val films: List<BaseItemDto>) {
        val asked = CountDownLatch(1)
        val requests = AtomicInteger()
        private val released = CountDownLatch(1)
        @Volatile private var status = 200
        fun release(status: Int = 200) {
            this.status = status
            released.countDown()
        }
        fun await(): Int {
            requests.incrementAndGet()
            asked.countDown()
            released.await(20, TimeUnit.SECONDS)
            return status
        }
    }
    @Volatile private var page = Held(films.take(100))
    @Volatile private var whole = Held(films)
    private val byAdded = Held(films.reversed())
    private val playStates = Held(emptyList())

    private val origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool()
        createContext("/") { exchange ->
            val query = exchange.requestURI.query.orEmpty()
            if (exchange.requestMethod == "POST") {
                exchange.sendResponseHeaders(204, -1)
                exchange.close()
                return@createContext
            }
            val held = when {
                "ids=" in query -> playStates
                "limit=" in query -> page
                "sortBy=DateCreated" in query -> byAdded
                else -> whole
            }
            val status = held.await()
            val body = ApiSerializer.json.encodeToString(
                BaseItemDtoQueryResult.serializer(),
                BaseItemDtoQueryResult(items = held.films, totalRecordCount = held.films.size, startIndex = 0),
            ).toByteArray()
            catching { // The app hangs up on a page it no longer needs.
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
        }
        start()
    }
    private val dir = Files.createTempDirectory("first-page-test").toFile()
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    init {
        val values = ConcurrentHashMap<String, Any>()
        App.platform = object : Platform by DesktopPlatform {
            override val appFiles = dir
            override val appCache = dir
            override val scope = appScope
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
        AppCache.clear()
        val base = "http://127.0.0.1:${origin.address.port}"
        App.prefs.login(base, "token", UUID.randomUUID().toString(), "Viewer")
        App.server.api.update(baseUrl = base, accessToken = "token")
    }

    private val owners = ArrayList<SemanticsOwner>()
    private val recomposer = FrameRecomposer(Dispatchers.Swing) {}
    private val scene = CanvasLayersComposeScene(
        recomposer, Density(1f), size = IntSize(1280, 800),
        platformContext = object : PlatformContext by PlatformContext.Empty() {
            override val semanticsOwnerListener = object : PlatformContext.SemanticsOwnerListener {
                override fun onSemanticsOwnerAppended(semanticsOwner: SemanticsOwner) { owners.add(semanticsOwner) }
                override fun onSemanticsOwnerRemoved(semanticsOwner: SemanticsOwner) { owners.remove(semanticsOwner) }
                override fun onSemanticsChange(semanticsOwner: SemanticsOwner) {}
                override fun onLayoutChange(semanticsOwner: SemanticsOwner, semanticsNodeId: Int) {}
            }
        },
    )

    @AfterTest fun stop() {
        for (held in listOf(page, whole, byAdded, playStates)) held.release()
        ui {
            scene.close()
            recomposer.close()
        }
        origin.stop(0)
        AppCache.clear()
        // A list is saved after it shows; a save still running would land in the next test's folder.
        runBlocking { appScope.coroutineContext.job.cancelAndJoin() }
        dir.deleteRecursively()
    }

    private fun <T> ui(action: () -> T): T {
        var result: Result<T>? = null
        SwingUtilities.invokeAndWait { result = catching(action) }
        return result!!.getOrThrow()
    }

    private fun frame() {
        Thread.sleep(5)
        ui {
            recomposer.performFrame(System.nanoTime())
            scene.measureAndLayout()
        }
    }

    /** The texts on screen, each with its distance from the top. */
    private fun placed(): Map<String, Float> = ui {
        val out = LinkedHashMap<String, Float>()
        fun walk(node: SemanticsNode) {
            if (!node.layoutInfo.isPlaced) return // Scrolled away, and kept by the grid for reuse.
            if (node.boundsInRoot.height > 0) node.config.getOrNull(SemanticsProperties.Text)?.forEach { out[it.text] = node.positionInRoot.y }
            node.children.forEach(::walk)
        }
        owners.toList().forEach { walk(it.rootSemanticsNode) }
        out
    }

    private fun texts() = placed().keys

    private fun filmsShown() = texts().filter { it.startsWith("Film ") }

    private fun waitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 15_000_000_000
        while (!condition()) {
            check(System.nanoTime() < deadline) { "no $what on screen: ${texts()}" }
            frame()
        }
    }

    private fun click(text: String) {
        ui {
            fun find(node: SemanticsNode): SemanticsNode? =
                if (node.config.getOrNull(SemanticsProperties.Text)?.any { it.text == text } == true) node
                else node.children.firstNotNullOfOrNull(::find)
            val at = owners.firstNotNullOf { find(it.rootSemanticsNode) }.boundsInRoot.center
            scene.sendPointerEvent(PointerEventType.Move, at)
            scene.sendPointerEvent(PointerEventType.Press, at, buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary)
            scene.sendPointerEvent(PointerEventType.Release, at, button = PointerButton.Primary)
        }
        frame()
    }

    private fun wheel(lines: Float) {
        ui { scene.sendPointerEvent(PointerEventType.Scroll, Offset(640f, 500f), scrollDelta = Offset(0f, lines)) }
        frame()
    }

    private val shown = mutableStateOf(true)

    private fun open() = ui {
        scene.setContent {
            CompositionLocalProvider(LocalShown provides shown) {
                Theme { LibraryScreen(Modifier, Screen.Library(library, "Films"), {}, {}) }
            }
        }
    }

    /** Opens a film over the library, or goes back from it. */
    private fun show(library: Boolean) {
        ui { shown.value = library }
        repeat(20) { frame() }
    }

    private fun openWithPageShown() {
        open()
        page.release()
        waitUntil("first page") { "Film 1000" in filmsShown() }
        waitUntil("request for the whole list") { whole.asked.count == 0L }
    }

    private val key get() = AppCache.listKey(library, Sort.NAME, false, "")

    private fun cached() = AppCache.getList(key)

    @Test fun thePageShowsFirstAndTheWholeListKeepsThePlaceScrolledTo() {
        open()
        waitUntil("request for the whole list") { whole.asked.count == 0L }
        page.release()
        waitUntil("first page") { "Film 1000" in filmsShown() }
        assertNull(cached(), "a page is not the list")

        waitUntil("end of the page") {
            wheel(1f)
            "Film 1099" in filmsShown()
        }
        repeat(100) { frame() } // The wheel's scroll glides on for a moment.
        val before = placed()
        whole.release()
        waitUntil("whole list") { cached() != null }
        repeat(20) { frame() }
        val after = placed()
        for (film in before.keys.filter { it.startsWith("Film ") }) assertEquals(before[film], after[film], film)
        assertEquals(films, cached()!!.items)
        repeat(40) { wheel(10f) }
        assertFalse("Film 1099" in filmsShown(), "scrolls on past the page")
    }

    @Test fun aPageThatComesLateIsIgnored() {
        open()
        waitUntil("both requests") { whole.asked.count == 0L && page.asked.count == 0L }
        whole.release()
        waitUntil("whole list") { "Film 1000" in filmsShown() }
        page.release()
        repeat(60) { wheel(20f) }
        waitUntil("end of the whole list") { "Film 1299" in filmsShown() }
    }

    @Test fun aFailedPageLeavesTheWholeListToShow() {
        open()
        page.release(status = 500)
        repeat(30) { frame() }
        assertEquals(emptyList(), filmsShown())
        whole.release()
        waitUntil("whole list") { "Film 1000" in filmsShown() }
        assertNotNull(cached())
    }

    @Test fun thePageStaysWithTheReasonWhenTheWholeListFails() {
        open()
        waitUntil("request for the whole list") { whole.asked.count == 0L }
        whole.release(status = 500)
        repeat(30) { frame() }
        page.release()
        waitUntil("reason") { texts().any { "Showing only the first 100" in it } }
        assertTrue("Film 1000" in filmsShown())
        assertNull(cached())
    }

    @Test fun aLongQueueIsPushedBesideThePage() {
        App.pending.putAll(List(25) { UUID.randomUUID().toString() }.associateWith { PlayState(5, played = false, lastPlayedMs = 1) })
        open()
        page.release()
        waitUntil("first page") { "Film 1000" in filmsShown() }
        assertEquals(1, whole.asked.count, "the whole list waits for the push")
        assertNull(cached(), "a page is not the list")
        playStates.release()
        whole.release()
        waitUntil("whole list") { cached() != null }
        assertEquals(films, cached()!!.items)
        assertEquals(1, page.requests.get(), "the page is not asked for again after the push")
    }

    @Test fun aPrefetchThatLandsAfterTheListFromAfterThePushReplacesNothing() {
        assertTrue(App.pending.all().isEmpty())
        AppCache.prefetchLibrariesNetwork(listOf(library))
        waitUntil("prefetch") { whole.asked.count == 0L }
        val prefetch = whole
        val after = films.drop(1)
        whole = Held(after)
        App.pending.putAll(List(25) { UUID.randomUUID().toString() }.associateWith { PlayState(5, played = false, lastPlayedMs = 1) })
        App.bumpLocalChanges()
        open()
        page.release()
        waitUntil("first page") { "Film 1000" in filmsShown() }
        playStates.release()
        waitUntil("request after the push") { whole.asked.count == 0L }
        whole.release()
        waitUntil("list from after the push") { cached()?.items == after && ListSnapshots.read(key)?.items == after }
        prefetch.release()
        repeat(100) { frame() }
        assertEquals(after, cached()!!.items)
        assertEquals(after, ListSnapshots.read(key)!!.items)
    }

    @Test fun nothingIsPrefetchedWhileProgressWaitsForItsPush() {
        val state = PlayState(5, played = false, lastPlayedMs = 1)
        App.pending.put("item", state)
        AppCache.prefetchLibrariesNetwork(listOf(library))
        repeat(50) { frame() }
        assertEquals(0, whole.requests.get())

        App.pending.confirm("item", state)
        whole.release()
        AppCache.prefetchLibrariesNetwork(listOf(library))
        waitUntil("prefetched list, in memory and on disk") { cached()?.items == films && ListSnapshots.read(key)?.items == films }
    }

    @Test fun nothingIsAskedForBeforePendingProgressIsPushed() {
        App.pending.put(UUID.randomUUID().toString(), PlayState(5, played = false, lastPlayedMs = 1))
        open()
        waitUntil("push") { playStates.asked.count == 0L }
        repeat(30) { frame() }
        assertEquals(1, page.asked.count)
        playStates.release()
        page.release()
        waitUntil("first page") { "Film 1000" in filmsShown() }
    }

    @Test fun theWholeListArrivesWhileAFilmIsOpen() {
        openWithPageShown()
        show(library = false)
        whole.release()
        waitUntil("whole list in the cache") { cached() != null }
        show(library = true)
        assertEquals(1, whole.requests.get())
        repeat(60) { wheel(20f) }
        waitUntil("end of the whole list") { "Film 1299" in filmsShown() }
    }

    @Test fun comingBackWaitsForTheRunningRequest() {
        openWithPageShown()
        repeat(3) {
            show(library = false)
            show(library = true)
        }
        whole.release()
        waitUntil("whole list in the cache") { cached() != null }
        repeat(20) { frame() }
        assertEquals(1, whole.requests.get())
    }

    @Test fun aListFromBeforeALocalChangeIsAskedForAgain() {
        openWithPageShown()
        show(library = false)
        App.bumpLocalChanges()
        show(library = true)
        assertEquals(1, whole.requests.get())
        whole.release()
        waitUntil("second request") { whole.requests.get() == 2 }
        waitUntil("fresh list") { cached()?.localChangesAtFetch == App.localChangesCount }
        repeat(20) { frame() }
        assertEquals(2, whole.requests.get())
    }

    @Test fun aListThatArrivesAfterAnAccountSwitchIsDropped() {
        openWithPageShown()
        val key = key
        show(library = false)
        AppCache.clear()
        whole.release()
        repeat(60) { frame() }
        assertNull(AppCache.getList(key))
        assertNull(ListSnapshots.read(key))
    }

    @Test fun retryAsksForThePageAndTheWholeListAgain() {
        openWithPageShown()
        whole.release(status = 500)
        waitUntil("reason") { texts().any { "Showing only the first 100" in it } }
        whole = Held(films)
        page = Held(films.take(100).map { it.copy(name = "New ${it.name}") })
        click("Retry")
        page.release()
        waitUntil("new first page") { "New Film 1000" in texts() }
        assertNull(cached())
        whole.release()
        waitUntil("whole list") { cached() != null }
        waitUntil("no reason") { texts().none { "Showing only" in it } }
    }

    private fun openDuringItsPrefetch() {
        assertTrue(App.pending.all().isEmpty()) // Loads it, which opening Libraries has done in the app.
        AppCache.prefetchLibrariesNetwork(listOf(library))
        waitUntil("prefetch") { whole.requests.get() == 1 }
        openWithPageShown()
    }

    @Test fun aLibraryOpenedDuringItsPrefetchDoesNotAskForTheListAgain() {
        openDuringItsPrefetch()
        whole.release()
        repeat(60) { wheel(20f) }
        waitUntil("end of the whole list") { "Film 1299" in filmsShown() }
        assertEquals(1, whole.requests.get())
    }

    @Test fun aFailedPrefetchGivesItsReasonToTheScreenThatWaitsForIt() {
        openDuringItsPrefetch()
        repeat(20) { frame() }
        whole.release(status = 500)
        waitUntil("reason") { texts().any { "Showing only the first 100" in it } }
        assertEquals(1, whole.requests.get())
    }

    @Test fun aNewSortOfABigLibraryShowsWithoutABlankFrame() {
        val many = List(5_000) { i ->
            films[0].copy(id = UUID(2, i.toLong()), name = "Film ${10_000 + i}", dateCreated = films[0].dateCreated!!.plusHours(i.toLong()))
        }
        whole = Held(many)
        open()
        whole.release()
        waitUntil("whole list") { "Film 10000" in filmsShown() }
        repeat(20) { wheel(10f) }
        repeat(100) { frame() } // The wheel's scroll glides on for a moment.
        val before = placed().filter { (text, top) -> text.startsWith("Film ") && top > 0 }
        assertFalse("Film 10000" in before)
        click(Sort.ADDED.label)
        // The server holds its answer back, so this is the order worked out here.
        waitUntil("order by date added") {
            val now = placed()
            assertTrue("Film 14999" in now || before.all { (film, top) -> now[film] == top }, "neither order: $now, before: $before")
            "Film 14999" in now
        }
        assertNull(AppCache.getList(AppCache.listKey(library, Sort.ADDED, false, "")))
    }

    /** Saves the library's list with its end cut off: only the first films can be read, as when the rest isn't read yet. */
    private fun saveHalfAList() {
        val result = BaseItemDtoQueryResult(items = films, totalRecordCount = films.size, startIndex = 0)
        val body = ApiSerializer.json.encodeToString(BaseItemDtoQueryResult.serializer(), result).toByteArray()
        val key = AppCache.listKey(library, Sort.NAME, false, "")
        ListSnapshots.write(key, ListAnswer(films, digest = null, body.copyOf(body.size * 2 / 3)))
    }

    @Test fun theFirstSavedFilmsShowWhileTheRestIsRead() {
        saveHalfAList()
        open()
        waitUntil("first saved films") { "Film 1000" in filmsShown() }
        assertNull(cached(), "the first films are not the list")
        waitUntil("request for the whole list") { whole.asked.count == 0L }
        whole.release()
        waitUntil("whole list") { cached() != null }
        assertEquals(films, cached()!!.items)
    }

    @Test fun aGridLeftFurtherDownWaitsForTheWholeList() {
        var visible by mutableStateOf(true)
        saveHalfAList()
        ui {
            scene.setContent {
                val saved = rememberSaveableStateHolder()
                Theme {
                    if (visible) saved.SaveableStateProvider("films") { LibraryScreen(Modifier, Screen.Library(library, "Films"), {}, {}) }
                }
            }
        }
        waitUntil("first saved films, at the top") { "Film 1000" in filmsShown() }
        assertNull(cached())
        whole.release()
        waitUntil("whole list") { cached() != null }
        repeat(30) { wheel(10f) }
        repeat(100) { frame() } // The wheel's scroll glides on for a moment.
        val before = filmsShown()
        assertFalse("Film 1000" in before)

        // As after a restart, with the same half list saved and none in memory. The server's answer is held back again.
        ui { visible = false }
        repeat(5) { frame() }
        AppCache.clear()
        saveHalfAList()
        whole = Held(films)
        ui { visible = true }
        waitUntil("request for the whole list") { whole.asked.count == 0L }
        repeat(30) { frame() }
        assertEquals(emptyList(), filmsShown())
        whole.release()
        waitUntil("whole list") { filmsShown().isNotEmpty() }
        repeat(30) { frame() }
        assertEquals(before, filmsShown())
    }
}
