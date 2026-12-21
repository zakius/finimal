@file:OptIn(InternalComposeUiApi::class, ExperimentalComposeUiApi::class)

package com.zakius.finimal.desktop

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asComposeCanvas
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerButtons
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.platform.FrameRecomposer
import androidx.compose.ui.platform.LocalPlatformPrefetchScheduler
import androidx.compose.ui.platform.PlatformContext
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.scene.CanvasLayersComposeScene
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntSize
import com.sun.management.ThreadMXBean
import com.sun.net.httpserver.HttpServer
import com.zakius.finimal.App
import com.zakius.finimal.AppCache
import com.zakius.finimal.KeyValueStore
import com.zakius.finimal.Platform
import com.zakius.finimal.Root
import com.zakius.finimal.Screen
import com.zakius.finimal.Theme
import finimal.core.catching
import java.awt.Color
import java.awt.GradientPaint
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.lang.management.ManagementFactory
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.LocalDateTime
import java.util.UUID
import java.util.concurrent.Executors
import javax.imageio.ImageIO
import javax.swing.SwingUtilities
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.swing.Swing
import kotlinx.serialization.json.Json
import org.jellyfin.sdk.JellyfinOptions
import org.jellyfin.sdk.model.DeviceInfo
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemDtoQueryResult
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.UserItemDataDto
import org.jetbrains.skia.PictureRecorder
import org.jetbrains.skia.Rect

/*
 * Drives the real screens the way the window does and prints what each frame costs the UI thread. Pictures are recorded,
 * not rasterized, as in the app, where the GPU draws them. Costs are CPU time, so a busy machine doesn't skew them much.
 * The server is a fake one on a local port with a big library: tools/gradle-in-container.sh :desktop:frameBench
 */

private const val WIDTH = 3840
private const val HEIGHT = 2560
private const val DENSITY = 2f
private const val FRAME_NS = 16_000_000L

private class MemoryStore : KeyValueStore {
    private val data = java.util.concurrent.ConcurrentHashMap<String, Any>()
    override fun get(key: String): Any? = data[key]
    override fun keys(): Set<String> = data.keys.toSet()
    override fun edit(block: MutableMap<String, Any?>.() -> Unit) {
        for ((k, v) in LinkedHashMap<String, Any?>().apply(block)) if (v == null) data.remove(k) else data[k] = v
    }
}

private fun userData(id: UUID, i: Int) = UserItemDataDto(
    playbackPositionTicks = if (i % 7 == 0) 6_000_000_000L else 0L, playCount = 0, isFavorite = false, played = i % 3 == 0,
    key = id.toString(), itemId = id, unplayedItemCount = null,
)

private val date = LocalDateTime.of(2020, 1, 1, 0, 0)

private fun item(group: Long, i: Int, type: BaseItemKind, name: String, series: UUID? = null) = UUID(group, i.toLong()).let { id ->
    BaseItemDto(
        id = id, type = type, name = name, sortName = name.lowercase(), dateCreated = date.plusDays(i.toLong()),
        premiereDate = date.minusDays(i.toLong()), productionYear = 1970 + i % 50, runTimeTicks = 60_000_000_000L + i * 600_000_000L,
        imageTags = mapOf(ImageType.PRIMARY to "tag$i"), userData = userData(id, i), indexNumber = i + 1,
        parentIndexNumber = if (series != null) 1 else null, seriesId = series, seriesName = if (series != null) "The Show" else null,
        seasonId = if (series != null) SEASON else null,
    )
}

private val SEASON = UUID(3, 0)
private val SHOW = UUID(1, 0)
private val libraries = listOf(
    BaseItemDto(id = UUID(9, 1), type = BaseItemKind.COLLECTION_FOLDER, name = "Movies", collectionType = CollectionType.MOVIES),
    BaseItemDto(id = UUID(9, 2), type = BaseItemKind.COLLECTION_FOLDER, name = "Shows", collectionType = CollectionType.TVSHOWS),
)
private val movies = List(2000) { item(0, it, BaseItemKind.MOVIE, "A Fairly Typical Movie Title $it") }
private val shows = List(40) { item(1, it, BaseItemKind.SERIES, "The Show $it") }
private val seasons = listOf(BaseItemDto(id = SEASON, type = BaseItemKind.SEASON, name = "Season 1", seriesId = SHOW))
private val episodes = List(300) { item(4, it, BaseItemKind.EPISODE, "An Episode With a Name $it", SHOW) }

private fun startServer(): HttpServer {
    fun list(items: List<BaseItemDto>) = Json.encodeToString(
        BaseItemDtoQueryResult.serializer(), BaseItemDtoQueryResult(items = items, totalRecordCount = items.size, startIndex = 0),
    ).toByteArray()
    val libraryJson = list(libraries)
    val movieJson = list(movies)
    val showJson = list(shows)
    val seasonJson = list(seasons)
    val episodeJson = list(episodes)
    val posters = List(8) { n ->
        val image = BufferedImage(400, 600, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        g.paint = GradientPaint(0f, 0f, Color.getHSBColor(n / 8f, 0.7f, 0.8f), 400f, 600f, Color.getHSBColor(n / 8f + 0.3f, 0.9f, 0.3f))
        g.fillRect(0, 0, 400, 600)
        g.dispose()
        ByteArrayOutputStream().also { ImageIO.write(image, "jpg", it) }.toByteArray()
    }
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.executor = Executors.newFixedThreadPool(4) { Thread(it).apply { isDaemon = true } }
    server.createContext("/") { exchange ->
        val path = exchange.requestURI.path
        val query = exchange.requestURI.query.orEmpty()
        val image = "/Images/" in path
        val body = when {
            image -> posters[(path.hashCode() and 0x7fffffff) % posters.size]
            path.endsWith("/Views") || path.endsWith("/UserViews") -> libraryJson
            path.endsWith("/Seasons") -> seasonJson
            path.endsWith("/Episodes") -> episodeJson
            path.endsWith("/Items") && libraries[1].id.toString().replace("-", "") in query.replace("-", "") -> showJson
            path.endsWith("/Items") -> movieJson
            else -> null
        }
        exchange.responseHeaders.add("Content-Type", if (image) "image/jpeg" else "application/json")
        if (image) exchange.responseHeaders.add("Cache-Control", "max-age=31536000")
        if (body == null) exchange.sendResponseHeaders(404, -1) else {
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        exchange.close()
    }
    server.start()
    return server
}

private val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean

/** Times every event on the UI thread: a long one holds up the next frame, wherever the work comes from. */
private class TimedQueue : java.awt.EventQueue() {
    var longest = 0L
    var total = 0L
    override fun dispatchEvent(event: java.awt.AWTEvent) {
        val start = threads.currentThreadCpuTime
        super.dispatchEvent(event)
        val cost = threads.currentThreadCpuTime - start
        longest = maxOf(longest, cost)
        total += cost
    }
}

/** The app's content in a scene that the bench steps frame by frame on the UI thread. */
private class Driver {
    private val recomposer = FrameRecomposer(Dispatchers.Swing) {}
    private val window = object : WindowInfo {
        override val isWindowFocused = true
        override val containerSize = IntSize(WIDTH, HEIGHT)
    }
    private val scene = CanvasLayersComposeScene(
        recomposer, Density(DENSITY), size = IntSize(WIDTH, HEIGHT),
        platformContext = object : PlatformContext by PlatformContext.Empty() { override val windowInfo = window },
    )
    private val recorder = PictureRecorder()
    private var clock = System.nanoTime()
    private val queue = TimedQueue().also { java.awt.Toolkit.getDefaultToolkit().systemEventQueue.push(it) }
    private var bytesAtFrameEnd = 0L
    private var mouse = Offset(WIDTH / 2f, HEIGHT / 2f)

    init {
        ui {
            scene.setContent {
                CompositionLocalProvider(LocalPlatformPrefetchScheduler provides ListPrefetch) {
                    Theme { Root(false, {}, listOf(Screen.Libraries)) { _, _, _ -> } }
                }
            }
        }
        repeat(20) { frame() }
    }

    fun <T> ui(action: () -> T): T {
        var result: Result<T>? = null
        SwingUtilities.invokeAndWait { result = catching(action) }
        return result!!.getOrThrow()
    }

    /**
     * Runs [input] and one frame. Returns the UI thread's longest event since the last frame and the sum of them all, in
     * CPU µs, and the KB it allocated. The events include the frame itself and work finished between frames.
     */
    fun frame(input: () -> Unit = {}): LongArray {
        Thread.sleep(6)
        clock += FRAME_NS
        ui {
            input()
            recomposer.performFrame(clock)
            scene.measureAndLayout()
            val canvas = recorder.beginRecording(Rect.makeWH(WIDTH.toFloat(), HEIGHT.toFloat()))
            scene.draw(canvas.asComposeCanvas())
            recorder.finishRecordingAsPicture().close()
        }
        return ui {
            val bytes = threads.currentThreadAllocatedBytes
            val cost = longArrayOf(queue.longest / 1000, queue.total / 1000, (bytes - bytesAtFrameEnd) / 1024)
            queue.longest = 0
            queue.total = 0
            bytesAtFrameEnd = bytes
            cost
        }
    }

    fun click(x: Float, y: Float) {
        mouse = Offset(x, y)
        scene.sendPointerEvent(PointerEventType.Move, mouse)
        scene.sendPointerEvent(PointerEventType.Press, mouse, buttons = PointerButtons(isPrimaryPressed = true), button = PointerButton.Primary)
        scene.sendPointerEvent(PointerEventType.Release, mouse, button = PointerButton.Primary)
    }
    fun move(x: Float, y: Float) {
        mouse = Offset(x, y)
        scene.sendPointerEvent(PointerEventType.Move, mouse)
    }
    fun wheel(lines: Float) {
        scene.sendPointerEvent(PointerEventType.Scroll, mouse, scrollDelta = Offset(0f, lines))
    }
    fun key(key: Key) {
        scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
        scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
    }
    fun picture(file: java.io.File) = ui {
        val surface = org.jetbrains.skia.Surface.makeRasterN32Premul(WIDTH, HEIGHT)
        scene.draw(surface.canvas.asComposeCanvas())
        file.writeBytes(surface.makeImageSnapshot().encodeToData()!!.bytes)
    }
    fun close() = ui {
        scene.close()
        recomposer.close()
    }
}

private val rounds = LinkedHashMap<String, MutableList<LongArray>>()

/** Records [costs] of one round of a scenario: the longest event of the worst, 95th percentile and median frame, and the total. */
private fun record(name: String, costs: List<LongArray>) {
    val sorted = costs.map { it[0] }.sorted()
    val row = longArrayOf(sorted.last(), sorted[(sorted.size - 1) * 95 / 100], sorted[sorted.size / 2], costs.sumOf { it[1] }, costs.sumOf { it[2] })
    rounds.getOrPut(name) { ArrayList() }.add(row)
}

private fun Driver.escape() {
    // Root handles Back through the navigation event dispatcher, which a bare scene lacks: use the bar's back arrow.
    click(56f, 64f)
}

fun main() {
    // The server's and the app's threads would keep a failed run alive.
    Thread.setDefaultUncaughtExceptionHandler { _, e ->
        e.printStackTrace()
        Runtime.getRuntime().halt(1)
    }
    val server = startServer()
    val dir = Files.createTempDirectory("frames").toFile()
    val memory = MemoryStore()
    App.platform = object : Platform by DesktopPlatform {
        override val store = memory
        override val appFiles = dir
        override val appCache = dir
        // DesktopPlatform's would save a device id in the real settings.
        override fun configure(options: JellyfinOptions.Builder) { options.deviceInfo = DeviceInfo("bench", "bench") }
    }
    App.prefs.login("http://127.0.0.1:${server.address.port}", "token", UUID(8, 8).toString(), "Viewer")
    val shots = System.getProperty("shots")?.let { java.io.File(it) }
    val cpuBefore = threads.currentThreadCpuTime
    ComposeHost.warmInBackground(DENSITY)
    println("warm-up: ${(threads.currentThreadCpuTime - cpuBefore) / 1_000_000} ms")
    val driver = Driver()
    val deadline = System.nanoTime() + 30_000_000_000
    while (AppCache.getList(AppCache.listKey()) == null) {
        check(System.nanoTime() < deadline) { "the libraries didn't load" }
        driver.frame()
    }
    repeat(5) { driver.frame() }
    repeat((System.getProperty("rounds") ?: "12").toInt()) { round ->
        fun shot(name: String) { if (shots != null && round == 0) driver.picture(java.io.File(shots, "$name.png")); driver.frame() }
        shot("libraries")
        record("open library", listOf(driver.frame { driver.click(400f, 200f) }) + List(40) { driver.frame() })
        shot("library")
        repeat(5) { driver.frame { driver.move(1900f, 1500f) } }
        record("scroll library", List(150) { driver.frame { driver.wheel(1f) } })
        shot("scrolled")
        record("refresh library", listOf(driver.frame { driver.key(Key.F5) }) + List(60) { driver.frame { driver.wheel(-0.5f) } })
        record("hover library", List(60) { i -> driver.frame { driver.move(200f + i * 55f, 1200f) } })
        record("leave library", listOf(driver.frame { driver.escape() }) + List(15) { driver.frame() })
        record("open shows", listOf(driver.frame { driver.click(400f, 340f) }) + List(30) { driver.frame() })
        record("open series", listOf(driver.frame { driver.click(200f, 600f) }) + List(40) { driver.frame() })
        shot("series")
        repeat(5) { driver.frame { driver.move(1900f, 1500f) } }
        record("scroll series", List(150) { driver.frame { driver.wheel(1f) } })
        record("refresh series", listOf(driver.frame { driver.key(Key.F5) }) + List(60) { driver.frame { driver.wheel(-0.5f) } })
        record("leave series", listOf(driver.frame { driver.escape() }) + List(15) { driver.frame() })
        driver.frame { driver.escape() }
        repeat(10) { driver.frame() }
    }
    println("%-18s %28s   %s".format("", "first round (cold JIT)", "median of later rounds"))
    println("%-18s %8s %8s %8s   %8s %8s %8s %9s %9s".format("longest block µs", "worst", "p95", "median", "worst", "p95", "median", "total", "KB"))
    for ((name, rows) in rounds) {
        val warm = rows.drop(rows.size / 2)
        fun median(column: Int) = warm.map { it[column] }.sorted()[warm.size / 2]
        println("%-18s %8d %8d %8d   %8d %8d %8d %9d %9d".format(
            name, rows[0][0], rows[0][1], rows[0][2], median(0), median(1), median(2), median(3), median(4)))
    }
    driver.close()
    dir.deleteRecursively()
    kotlin.system.exitProcess(0)
}
