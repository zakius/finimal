package com.zakius.finimal.desktop

import com.sun.net.httpserver.HttpServer
import com.zakius.finimal.App
import com.zakius.finimal.AppCache
import com.zakius.finimal.DisplayState
import com.zakius.finimal.KeyValueStore
import com.zakius.finimal.ListAnswer
import com.zakius.finimal.ListSnapshots
import com.zakius.finimal.Platform
import com.zakius.finimal.Server
import com.zakius.finimal.Sort
import com.zakius.finimal.keepUnchanged
import com.zakius.finimal.localDisplayState
import finimal.core.PlayState
import finimal.core.catching
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jellyfin.sdk.JellyfinOptions
import org.jellyfin.sdk.api.client.extensions.imageApi
import org.jellyfin.sdk.api.client.util.ApiSerializer
import org.jellyfin.sdk.model.DeviceInfo
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemDtoQueryResult
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageFormat
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.UserItemDataDto

class CacheTest {
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    @AfterTest fun cleanup() {
        AppCache.clear()
        // A prefetch saves its list after handing it over; a save still running would land in the next test's folder.
        runBlocking { appScope.coroutineContext.job.cancelAndJoin() }
    }

    private fun movie(
        name: String,
        sortName: String = name,
        added: LocalDateTime? = null,
        released: LocalDateTime? = null,
    ) = BaseItemDto(
        id = UUID.randomUUID(),
        type = BaseItemKind.MOVIE,
        name = name,
        sortName = sortName,
        dateCreated = added,
        premiereDate = released,
    )

    @Test fun seriesEpisodesAutomaticallySeedEverySeason() {
        val base = "https://example.test"
        val user = "user-1"
        val seriesId = UUID.randomUUID()
        val s1 = UUID.randomUUID()
        val s2 = UUID.randomUUID()
        val ep1 = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.EPISODE, name = "E1", seriesId = seriesId, seasonId = s1)
        val ep2 = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.EPISODE, name = "E2", seriesId = seriesId, seasonId = s2)
        val ep3 = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.EPISODE, name = "E3", seriesId = seriesId, seasonId = s2)

        AppCache.putList(listOf(base, user, seriesId.toString(), "episodes"), listOf(ep1, ep2, ep3), fromNetwork = true, localChanges = 0)

        val season1 = AppCache.getList(listOf(base, user, s1.toString()))
        val season2 = AppCache.getList(listOf(base, user, s2.toString()))
        assertNotNull(season1)
        assertNotNull(season2)
        assertEquals(listOf(ep1), season1.items)
        assertEquals(listOf(ep2, ep3), season2.items)
        assertEquals(true, season2.fromNetwork)
    }

    @Test fun deriveLibraryListSortsAndSearchesInstantly() {
        val base = "https://example.test"
        val user = "user-1"
        val libId = "lib-movies"
        val a = movie("Alpha", added = LocalDateTime.of(2024, 1, 1, 0, 0), released = LocalDateTime.of(2020, 1, 1, 0, 0))
        val b = movie("Beta Matrix", added = LocalDateTime.of(2025, 6, 1, 0, 0), released = LocalDateTime.of(2023, 5, 1, 0, 0))
        val c = movie("Matrix Reloaded", added = LocalDateTime.of(2024, 12, 1, 0, 0), released = LocalDateTime.of(2003, 5, 1, 0, 0))

        AppCache.putList(listOf(base, user, libId, Sort.NAME, false, ""), listOf(a, b, c), fromNetwork = true, localChanges = 0)

        val byAdded = AppCache.deriveLibraryList(base, user, libId, Sort.ADDED, unplayed = false, query = "")
        assertEquals(listOf(b, c, a), byAdded)

        val byReleased = AppCache.deriveLibraryList(base, user, libId, Sort.RELEASED, unplayed = false, query = "")
        assertEquals(listOf(b, a, c), byReleased)

        val searched = AppCache.deriveLibraryList(base, user, libId, Sort.NAME, unplayed = false, query = "matrix")
        assertEquals(listOf(c, b), searched)

        AppCache.clear()
        assertNull(AppCache.deriveLibraryList(base, user, libId, Sort.ADDED, unplayed = false, query = ""))
    }

    @Test fun cachedOrderingMatchesLowercaseAndIsoKeys() {
        val date = LocalDateTime.of(2024, 1, 1, 0, 0)
        val items = listOf("Z", "_", "a", "A", "AΣ", "aς", "İstanbul", "i", "Ａ", "Alpha").mapIndexed { i, name ->
            movie(name, released = if (i % 3 == 0) null else date.plusNanos(i.toLong()))
                .copy(productionYear = if (i % 2 == 0) 2024 else null)
        }
        AppCache.putList(listOf("base", "user", "lib", Sort.NAME, false, ""), items, true, 0)
        fun sorted(sort: Sort) = AppCache.deriveLibraryList("base", "user", "lib", sort, false, "")
        val byName = compareBy<BaseItemDto> { it.sortName!!.lowercase() }
        val byDate = compareByDescending<BaseItemDto> { it.premiereDate?.toString() ?: it.productionYear?.toString().orEmpty() }
        assertEquals(items.sortedWith(byName), sorted(Sort.NAME))
        assertEquals(items.sortedWith(byDate.then(byName)), sorted(Sort.RELEASED))
    }

    private fun useTempPlatform() {
        val dir = Files.createTempDirectory("cache-test").toFile()
        val values = mutableMapOf<String, Any?>("baseUrl" to "base", "userId" to "user")
        App.platform = object : Platform by DesktopPlatform {
            override val appFiles = dir
            override val appCache = dir
            override val scope = appScope
            // DesktopPlatform's would save a device id in the real settings.
            override fun configure(options: JellyfinOptions.Builder) { options.deviceInfo = DeviceInfo("test", "test") }
            override val store = object : KeyValueStore {
                override fun get(key: String) = values[key]
                override fun keys() = values.keys.toSet()
                override fun edit(block: MutableMap<String, Any?>.() -> Unit) = values.block()
            }
        }
    }

    private fun userData(id: UUID, played: Boolean, positionTicks: Long = 0) = UserItemDataDto(
        playbackPositionTicks = positionTicks,
        playCount = 0,
        isFavorite = false,
        played = played,
        lastPlayedDate = LocalDateTime.of(2024, 1, 1, 0, 0),
        key = "",
        itemId = id,
    )

    @Test fun snapshotKeepsEveryFieldAndSurvivesADamagedFile() {
        useTempPlatform()
        val key = listOf("base", "user", "lib", Sort.NAME, false, "")
        val items = List(500) { i ->
            val item = movie("Zażółć 日本 🎬 \"$i\"", released = LocalDateTime.of(2020, 1, 1, 12, 30))
            item.copy(
                userData = userData(item.id, played = i % 2 == 0, positionTicks = i.toLong()),
                imageTags = mapOf(ImageType.PRIMARY to "tag-$i"),
                overview = "Long text. ".repeat(50),
            )
        }
        fun answer(items: List<BaseItemDto>): ListAnswer {
            val result = BaseItemDtoQueryResult(items = items, totalRecordCount = items.size, startIndex = 0)
            return ListAnswer(items, digest = null, ApiSerializer.encodeRequestBody(result)!!.toByteArray())
        }
        ListSnapshots.write(key, answer(items))
        assertEquals(items, ListSnapshots.read(key)?.items)
        ListSnapshots.write(key, answer(items.take(1)))
        assertEquals(items.take(1), ListSnapshots.read(key)?.items)
        assertNull(ListSnapshots.readHead(key, 100), "a list this short is read whole at once")
        ListSnapshots.write(key, answer(items))
        assertEquals(items.take(100), ListSnapshots.readHead(key, 100))

        val files = App.platform.appCache.resolve("lists").listFiles()!!
        assertEquals(1, files.size, "no temp file is left behind")
        files.single().writeText("[{")
        assertNull(ListSnapshots.read(key))
        assertNull(ListSnapshots.readHead(key, 100))
        files.single().writeText(ApiSerializer.json.encodeToString(items))
        assertEquals(items, ListSnapshots.read(key)?.items, "a list saved by 0.10.26")
        assertEquals(items.take(100), ListSnapshots.readHead(key, 100))
    }

    @Test fun everyoneWhoWantsTheSavedCopyAtOnceGetsItFromOneRead() = runBlocking {
        useTempPlatform()
        val key = AppCache.listKey("lib", Sort.NAME, false, "")
        val result = BaseItemDtoQueryResult(items = List(5_000) { i -> movie("Film $i") }, totalRecordCount = 5_000, startIndex = 0)
        ListSnapshots.write(key, ListAnswer(result.items, digest = null, ApiSerializer.encodeRequestBody(result)!!.toByteArray()))
        val reads = List(4) { async(Dispatchers.IO) { AppCache.getOrReadList(key)!!.items } }.map { it.await() }
        assertEquals(result.items, reads[0])
        for (read in reads) assertSame(reads[0], read)
    }

    @Test fun onlyASearchNamesALimit() = runBlocking {
        useTempPlatform()
        val queries = ArrayList<String>()
        val web = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        web.createContext("/") { exchange ->
            queries += exchange.requestURI.query
            val bytes = """{"Items":[],"TotalRecordCount":0,"StartIndex":0}""".toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { out -> out.write(bytes) }
        }
        web.start()
        App.prefs.login("http://127.0.0.1:${web.address.port}", "token", UUID.randomUUID().toString(), "Viewer")
        val server = Server()
        server.items(null, Sort.NAME, false, "amber")
        server.items(UUID.randomUUID().toString(), Sort.NAME, false, "amber")
        server.items(UUID.randomUUID().toString(), Sort.NAME, false, "")
        web.stop(0)
        // Without one, Jellyfin sends 100 results and leaves the rest out.
        assertTrue("limit=300" in queries[0], queries[0])
        assertTrue("limit=1000" in queries[1], queries[1])
        assertFalse("limit=" in queries[2], queries[2])
    }

    @Test fun anUnchangedAnswerKeepsTheHeldListAndIsNotDecoded() = runBlocking {
        useTempPlatform()
        val id = UUID.randomUUID()
        fun body(name: String) = """{"Items":[{"Id":"$id","Name":"$name","Type":"Movie","MediaType":"Video","VideoType":"FromANewerServer"}],"TotalRecordCount":1,"StartIndex":0}"""
        val bodies = ArrayDeque(listOf(body("A"), body("A"), body("B")))
        val web = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        web.createContext("/") { exchange ->
            val bytes = bodies.removeFirst().toByteArray()
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { out -> out.write(bytes) }
        }
        web.start()
        App.prefs.login("http://127.0.0.1:${web.address.port}", "token", UUID.randomUUID().toString(), "Viewer")
        val server = Server()
        val key = AppCache.listKey("lib", Sort.NAME, false, "")
        suspend fun load(held: AppCache.ListEntry?) = server.answer(held) { api -> items(null, Sort.NAME, false, "", api) }

        val first = load(held = null)
        ListSnapshots.write(key, first)
        val saved = ListSnapshots.read(key)!!
        assertEquals(first.items, saved.items)
        assertEquals(first.digest, saved.digest, "the saved list is recognised after a restart")
        AppCache.putList(key, saved.items, fromNetwork = false, digest = saved.digest)
        val held = AppCache.getList(key)!!

        val same = load(held)
        assertSame(held.items, same.items)
        assertEquals(held.digest, same.digest)
        val file = App.platform.appCache.resolve("lists").listFiles()!!.single()
        file.delete()
        ListSnapshots.write(key, same)
        assertEquals(held.items, ListSnapshots.read(key)?.items, "a removed file is saved again")

        assertEquals("B", load(held).items.single().name)
        web.stop(0)
    }

    @Test fun unsyncedStateOverridesTheServerInRowsAndTheUnplayedFilter() {
        useTempPlatform()
        val watched = movie("A").let { it.copy(userData = userData(it.id, played = true)) }
        val resumed = movie("B").let { it.copy(userData = userData(it.id, played = false, positionTicks = 5)) }
        val fresh = movie("C")
        AppCache.putList(listOf("base", "user", "lib", Sort.NAME, false, ""), listOf(watched, resumed, fresh), true, 0)
        fun unplayed(query: String = "") = AppCache.deriveLibraryList("base", "user", "lib", Sort.NAME, true, query)

        assertEquals(listOf(resumed, fresh), unplayed())
        assertEquals(DisplayState(5, played = false, unsynced = false), resumed.localDisplayState())
        assertEquals(DisplayState(0, played = false, unsynced = false), fresh.localDisplayState())

        App.pending.put(watched.id.toString(), PlayState(7, played = false, lastPlayedMs = 1))
        App.pending.put(fresh.id.toString(), PlayState(0, played = true, lastPlayedMs = 1))
        assertEquals(listOf(watched, resumed), unplayed())
        assertEquals(listOf(watched), unplayed("a"))
        assertEquals(DisplayState(7, played = false, unsynced = true), watched.localDisplayState())
        assertEquals(DisplayState(0, played = true, unsynced = true), fresh.localDisplayState())
    }

    @Test fun aRefreshKeepsTheObjectsOfUnchangedItems() {
        val a = movie("A")
        val b = movie("B")
        val shown = listOf(a, b)

        assertSame(shown, keepUnchanged(shown, listOf(a.copy(), b.copy())))

        val renamed = b.copy(name = "B2")
        val added = movie("C")
        val merged = keepUnchanged(shown, listOf(added, a.copy(), renamed))
        assertEquals(listOf(added, a, renamed), merged)
        assertSame(a, merged[1])

        assertEquals(listOf(b, a), keepUnchanged(shown, listOf(b.copy(), a.copy())))
        assertEquals(listOf(a), keepUnchanged(shown, listOf(a.copy())))
    }

    @Test fun viewsOfOneLibraryShareEqualItems() {
        fun view(sort: Sort, unplayed: Boolean = false, library: String = "lib") = listOf("base", "user", library, sort, unplayed, "")
        val a = movie("A")
        val b = movie("B")
        val c = movie("C")
        AppCache.putList(view(Sort.NAME), listOf(a, b, c), true, 0)
        AppCache.putList(view(Sort.NAME, unplayed = true), listOf(a.copy()), true, 0)

        val changed = b.copy(name = "B2")
        val added = AppCache.shareItems(view(Sort.ADDED), shown = null, listOf(c.copy(), changed, a.copy()))
        assertEquals(listOf(c, changed, a), added)
        assertSame(c, added[0])
        assertSame(changed, added[1])
        assertSame(a, added[2])

        val onScreen = listOf(c.copy(), a.copy())
        assertSame(onScreen, AppCache.shareItems(view(Sort.ADDED), onScreen, listOf(c.copy(), a.copy())), "nothing is drawn again")
        val elsewhere = a.copy()
        assertSame(elsewhere, AppCache.shareItems(view(Sort.NAME, library = "other"), null, listOf(elsewhere)).single())
    }

    @Test fun aLibraryStaysInMemoryWhileManySeriesAreLoaded() {
        val library = listOf("base", "user", "lib", Sort.NAME, false, "")
        AppCache.putList(library, listOf(movie("A")), true, 0)
        repeat(100) { i -> AppCache.putList(listOf("base", "user", "series-$i"), listOf(movie("Season 1")), true, 0) }
        assertNotNull(AppCache.getList(library))
        assertNull(AppCache.getList(listOf("base", "user", "series-0")))
        AppCache.clear()
        assertNull(AppCache.getList(library))
    }

    @Test fun imageUrlsAreTheOnesTheSdkMakes() {
        useTempPlatform()
        App.prefs.baseUrl = "https://example.test/jellyfin"
        val server = Server()
        for (tag in listOf("0123456789abcdef0123456789abcdef", "needs escaping/&é")) {
            for ((type, width) in listOf(ImageType.PRIMARY to 400, ImageType.PRIMARY to 320, ImageType.BACKDROP to 400)) {
                val item = movie("A").copy(imageTags = mapOf(type to tag))
                val fromSdk = server.api.imageApi.getItemImageUrl(item.id, type, maxWidth = width, tag = tag, format = ImageFormat.WEBP, quality = 80)
                assertEquals(fromSdk, server.imageUrl(item, type, width))
            }
        }
    }

    @Test fun leavingAListStopsItsDownload() = runBlocking {
        useTempPlatform()
        val sending = CountDownLatch(1)
        val hungUp = CountDownLatch(1)
        val web = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        web.executor = Executors.newCachedThreadPool()
        web.createContext("/") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            // An endless answer: only the app hanging up ends it.
            try {
                while (true) {
                    exchange.responseBody.write(ByteArray(16_384) { ' '.code.toByte() })
                    exchange.responseBody.flush()
                    sending.countDown()
                    Thread.sleep(5)
                }
            } catch (_: IOException) {
                hungUp.countDown()
            }
        }
        web.start()
        App.prefs.login("http://127.0.0.1:${web.address.port}", "token", UUID.randomUUID().toString(), "Viewer")
        val server = Server()
        var outcome: Result<ListAnswer>? = null
        val list = launch(Dispatchers.IO) { outcome = catching { server.answer(null) { api -> items(null, Sort.NAME, false, "", api) } } }
        assertTrue(sending.await(10, TimeUnit.SECONDS))
        delay(200) // The answer's headers have arrived, and the app is reading the body.
        list.cancel()
        val stopped = hungUp.await(5, TimeUnit.SECONDS)
        web.stop(0)
        assertTrue(stopped, "still downloading 5 s after leaving")
        withTimeout(5_000) { list.join() }
        assertNull(outcome, "leaving is a cancellation, not a failure to reach the server")
    }

    /** A server whose answer to a library's list waits for the returned latch; the counter is the times it was asked. */
    private fun slowServer(): Triple<HttpServer, CountDownLatch, AtomicInteger> {
        useTempPlatform()
        val release = CountDownLatch(1)
        val asked = AtomicInteger()
        val web = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        web.executor = Executors.newCachedThreadPool()
        web.createContext("/") { exchange ->
            asked.incrementAndGet()
            release.await(20, TimeUnit.SECONDS)
            val bytes = """{"Items":[{"Id":"${UUID.randomUUID()}","Name":"A","Type":"Movie"}],"TotalRecordCount":1,"StartIndex":0}""".toByteArray()
            catching { // The app hangs up when it cancels the prefetch.
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { out -> out.write(bytes) }
            }
        }
        web.start()
        val base = "http://127.0.0.1:${web.address.port}"
        App.prefs.login(base, "token", UUID.randomUUID().toString(), "Viewer")
        App.server.api.update(baseUrl = base, accessToken = "token")
        assertTrue(App.pending.all().isEmpty()) // Loads it, which opening Libraries has done in the app.
        return Triple(web, release, asked)
    }

    private suspend fun prefetchUntilAsked(library: String, asked: AtomicInteger) {
        AppCache.prefetchLibrariesNetwork(listOf(library))
        withTimeout(10_000) { while (asked.get() == 0) delay(5) }
    }

    @Test fun aScreenTakesOverTheRunningPrefetchOfItsList() = runBlocking {
        val (web, release, asked) = slowServer()
        val library = UUID.randomUUID().toString()
        val key = AppCache.listKey(library, Sort.NAME, false, "")
        prefetchUntilAsked(library, asked)
        val joined = async(start = CoroutineStart.UNDISPATCHED) { AppCache.joinPrefetch(key) }
        release.countDown()
        assertEquals("A", joined.await()?.getOrThrow()?.items?.single()?.name)
        web.stop(0)
    }

    @Test fun aPrefetchFromBeforeALocalChangeIsNotTakenOver() = runBlocking {
        val (web, release, asked) = slowServer()
        val library = UUID.randomUUID().toString()
        prefetchUntilAsked(library, asked)
        App.bumpLocalChanges()
        assertNull(AppCache.joinPrefetch(AppCache.listKey(library, Sort.NAME, false, "")))
        release.countDown()
        web.stop(0)
    }

    @Test fun aSeriesPrefetchFromBeforeALocalChangeIsNotKept() = runBlocking {
        val (web, release, asked) = slowServer()
        for (changed in listOf(true, false)) {
            val series = UUID.randomUUID().toString()
            val before = asked.get()
            AppCache.prefetchSeries(series)
            withTimeout(10_000) { while (asked.get() < before + 2) delay(5) }
            if (changed) App.bumpLocalChanges()
            release.countDown()
            withTimeout(10_000) { appScope.coroutineContext.job.children.forEach { it.join() } }
            for (key in listOf(AppCache.listKey(series), AppCache.listKey(series, "episodes"))) {
                assertEquals(if (changed) null else "A", AppCache.getList(key)?.items?.single()?.name)
                assertEquals(if (changed) null else "A", ListSnapshots.read(key)?.items?.single()?.name)
            }
        }
        web.stop(0)
    }

    @Test fun aCancelledPrefetchDoesNotFailTheScreenThatJoinedIt() = runBlocking {
        val (web, release, asked) = slowServer()
        val library = UUID.randomUUID().toString()
        prefetchUntilAsked(library, asked)
        val joined = async(start = CoroutineStart.UNDISPATCHED) { AppCache.joinPrefetch(AppCache.listKey(library, Sort.NAME, false, "")) }
        AppCache.clear()
        assertNull(withTimeout(10_000) { joined.await() })
        release.countDown()
        web.stop(0)
    }
}
