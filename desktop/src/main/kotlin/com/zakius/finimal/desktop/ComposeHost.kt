package com.zakius.finimal.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.ComposePanel
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalPlatformPrefetchScheduler
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.serviceLoaderEnabled
import com.zakius.finimal.App
import com.zakius.finimal.AppIcons
import com.zakius.finimal.GlyphIcon
import com.zakius.finimal.Root
import com.zakius.finimal.Screen
import com.zakius.finimal.Theme
import com.zakius.finimal.Toasts
import finimal.core.catching
import java.awt.CardLayout
import java.io.File
import javax.swing.JComponent
import javax.swing.JFrame
import javax.swing.JPanel
import javax.swing.SwingUtilities
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Dispatcher
import okio.Path.Companion.toOkioPath
import org.jetbrains.skia.FontMgr
import org.jetbrains.skiko.Library as SkikoLibrary

val LocalWindow = compositionLocalOf<WindowControl?> { null }

/**
 * Isolated Compose/Skiko/Coil host so [MainKt] and [FastStart] never load Compose, Skiko, Material3, or Coil
 * on the cold-start critical path. Mounted seamlessly into the same [JFrame] on first navigation.
 */
internal object ComposeHost {
    @Volatile private var imageLoaderRegistered = false

    @Synchronized
    fun registerImageLoader() {
        if (imageLoaderRegistered) return
        imageLoaderRegistered = true
        SingletonImageLoader.setSafe(::imageLoader)
    }

    /**
     * Pre-warms Coil, Skiko native library, and FontMgr on a background thread after the fast first frame paints, then
     * renders one off-screen frame of the widgets the first screens use. That frame loads and links the Compose, Material3
     * and Coil classes and looks up the fonts, which otherwise took about 250 ms of the first click on the UI thread.
     */
    fun warmInBackground(density: Float) {
        registerImageLoader()
        catching { SkikoLibrary.load() }
        catching { FontMgr.default }
        catching {
            synchronized(warmFrame) {
                if (mounting) return@catching
                val scene = ImageComposeScene(640, 400, Density(density)) { WarmFrame() }
                try {
                    scene.render().close()
                } finally {
                    scene.close()
                }
            }
        }
    }

    /**
     * Held while the warm-up frame exists. Compose UI keeps global caches without locks (NodeKind's class map), so a scene
     * built on the EDT at the same time corrupts them: a click during the warm-up threw in composition and froze the UI.
     * Once [mount] has started, the warm-up frame is skipped.
     */
    private val warmFrame = Any()

    @Volatile
    private var mounting = false

    /** EDT only: the empty panel [prepare] attached, until [mount] takes it. */
    private var prepared: ComposePanel? = null

    /**
     * Puts [fast], the frame's content pane, in a card layout with an empty ComposePanel as the hidden card. Attaching the
     * panel creates its GL context and Compose scene (about 100 ms on the UI thread) while the window waits for the first
     * click, instead of on it. [mount] then shows that card. The panel must stay in this container: removing it runs
     * removeNotify, which destroys the GL context.
     */
    fun prepare(frame: JFrame, fast: JComponent) {
        // Before anything moves: adding [fast] to the cards takes it out of the window.
        val panel = ComposePanel()
        val cards = JPanel(CardLayout())
        cards.background = frame.background
        cards.add(fast, "fast")
        cards.add(panel, "compose")
        frame.contentPane = cards
        frame.validate()
        fast.requestFocusInWindow()
        prepared = panel
    }

    @OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.compose.ui.InternalComposeUiApi::class)
    fun mount(frame: JFrame, control: WindowControl, initialStack: List<Screen>?): () -> Unit {
        // A click during the warm-up frame waits for it (see [warmFrame]); the click would spend that time loading the same classes.
        mounting = true
        synchronized(warmFrame) {}
        registerImageLoader()
        val ready = prepared
        prepared = null
        val panel = ready ?: ComposePanel()
        panel.setContent {
            Theme {
                CompositionLocalProvider(LocalWindow provides control, LocalPlatformPrefetchScheduler provides ListPrefetch) {
                    Box(Modifier.fillMaxSize()) {
                        Root(
                            openDownloads = false,
                            openedDownloads = {},
                            initialStack = initialStack,
                        ) { id, onBack, onPlay -> PlayerScreen(id, onBack, onPlay) }
                        ToastHost(Modifier.align(Alignment.BottomCenter))
                    }
                }
            }
        }
        val cards = ready?.parent as JPanel?
        if (cards != null) {
            (cards.layout as CardLayout).show(cards, "compose")
            for (c in cards.components) if (c !== panel) cards.remove(c)
        } else {
            frame.contentPane = panel
        }
        frame.revalidate()
        frame.repaint()
        SwingUtilities.invokeLater { panel.requestFocusInWindow() }
        return { catching { panel.dispose() } }
    }

    /**
     * Images get their own higher-concurrency dispatcher, so a screen of posters loads in parallel without queuing behind
     * or ahead of API calls. Disk cache lives in [App.platform.appCache] so posters survive restarts. The ServiceLoader
     * scan is off, as on Android, and the one fetcher is added here: in the ProGuard build the scan found a registration
     * whose class had been stripped, and no image loaded.
     */
    private fun imageLoader(ctx: PlatformContext) = ImageLoader.Builder(ctx)
        .serviceLoaderEnabled(false)
        .memoryCache {
            MemoryCache.Builder()
                .maxSizeBytes(128L * 1024 * 1024)
                .build()
        }
        .diskCache {
            DiskCache.Builder()
                .directory(File(App.platform.appCache, "images").toOkioPath())
                .maxSizeBytes(200L * 1024 * 1024)
                .build()
        }
        .components {
            add(OkHttpNetworkFetcherFactory(callFactory = {
                App.http.newBuilder().dispatcher(Dispatcher().apply {
                    maxRequests = 64
                    maxRequestsPerHost = 16
                }).build()
            }))
        }
        .build()

    fun checkPlayer(): Int = try {
        // Load one class from each runtime module added beyond the defaults in desktop/build.gradle.kts. A trimmed runtime
        // can lack one while the Gradle run on the full JDK works, as happened when dbus-java needed jdk.security.auth.
        listOf(
            "com.sun.security.auth.module.UnixSystem",
            "javax.naming.directory.InitialDirContext",
            "sun.misc.Unsafe",
            "sun.security.ec.ECKeyFactory",
        ).forEach { Class.forName(it) }
        val icon = File.createTempFile("finimal-check", ".png")
        icon.deleteOnExit()
        icon.writeBytes(object {}.javaClass.getResource("/finimal.png")!!.readBytes())
        val image = runBlocking {
            val loader = imageLoader(PlatformContext.INSTANCE)
            val request = ImageRequest.Builder(PlatformContext.INSTANCE).data(icon).build()
            loader.execute(request)
        }
        check(image is SuccessResult) { "images don't load: ${(image as? ErrorResult)?.throwable}" }
        ScreenSaver.checkWindows()
        val mpv = Mpv(mapOf("ao" to "null"))
        mpv.resize(64, 36)
        mpv.load("av://lavfi:testsrc=duration=1:size=64x48:rate=10", 0.0)
        val deadline = System.currentTimeMillis() + 20_000
        while ((mpv.frame == null || !mpv.eof) && mpv.error == null && System.currentTimeMillis() < deadline) Thread.sleep(50)
        // A duration proves the file opened, since an idle mpv draws black frames too.
        val ok = mpv.frame != null && mpv.duration > 0.5 && mpv.eof && mpv.error == null
        println(if (ok) "player ok" else "player failed: frame=${mpv.frame != null} duration=${mpv.duration} eof=${mpv.eof} error=${mpv.error}")
        mpv.close()
        if (ok) 0 else 1
    } catch (e: Throwable) {
        println("player failed: $e")
        1
    }
}

/** What a library screen draws, with placeholder content: no server, account or navigation state. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WarmFrame() {
    Theme {
        Column {
            TopAppBar(
                title = { Text("Movies") },
                navigationIcon = { IconButton({}) { GlyphIcon(AppIcons.ARROW_BACK, "Back") } },
                actions = { IconButton({}) { GlyphIcon(AppIcons.SEARCH, "Search") } },
            )
            Row(Modifier.padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(true, {}, { Text("Name") })
                FilterChip(false, {}, { Text("Unplayed") })
            }
            LazyVerticalGrid(GridCells.Adaptive(140.dp), Modifier.fillMaxSize().padding(8.dp)) {
                items(8) { i ->
                    Column {
                        AsyncImage(null, null, Modifier.fillMaxWidth().aspectRatio(2f / 3).background(Color.DarkGray))
                        Text("Title $i (1999)", maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text("1999 · 2m", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
}

@Composable
private fun ToastHost(modifier: Modifier) {
    val toast = Toasts.current
    var shown by remember { mutableStateOf<Pair<Int, String>?>(null) }
    LaunchedEffect(toast) {
        shown = toast
        delay(3_000)
        shown = null
    }
    val current = shown
    if (current != null) {
        val (_, text) = current
        Text(
            text,
            modifier
                .padding(32.dp)
                .background(MaterialTheme.colorScheme.inverseSurface, MaterialTheme.shapes.small)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            color = MaterialTheme.colorScheme.inverseOnSurface,
        )
    }
}
