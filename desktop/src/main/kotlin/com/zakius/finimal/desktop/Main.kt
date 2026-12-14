package com.zakius.finimal.desktop

import com.zakius.finimal.App
import com.zakius.finimal.AppCache
import com.zakius.finimal.LibraryEntry
import com.zakius.finimal.ListSnapshots
import com.zakius.finimal.Screen
import finimal.core.catching
import java.awt.AWTEvent
import java.awt.Frame
import java.awt.KeyboardFocusManager
import java.awt.Toolkit
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.swing.JFrame
import javax.swing.SwingUtilities
import javax.swing.WindowConstants
import kotlin.concurrent.thread
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    if ("--check-player" in args) exitProcess(ComposeHost.checkPlayer())
    if ("--train-aot" in args) exitProcess(trainAot())

    // Must be set before any AWT Window/Frame peer is created.
    System.setProperty("sun.awt.noerasebackground", "true")
    if (System.getProperty("skiko.rendering.laf.global") == null) System.setProperty("skiko.rendering.laf.global", "false")
    if (System.getProperty("skiko.linux.autodpi") == null) System.setProperty("skiko.linux.autodpi", "false")

    App.platform = DesktopPlatform
    val os = System.getProperty("os.name")
    val isLinux = os.startsWith("Linux")
    val display = if (isLinux) System.getenv("DISPLAY").orEmpty() else ""

    // Read settings.json immediately via our zero-dependency FlatJson parser (~0.5 ms, no NIO/sockets).
    val store = DesktopPlatform.store
    val cachedScale = (store["window.uiScale"] as Number?)?.toInt()
    val cachedDisplay = store["window.uiScaleDisplay"] as String?
    val cachedDark = store["window.dark"] as Boolean?
    val scalePreset = System.getProperty("sun.java2d.uiScale") != null || System.getenv("J2D_UISCALE") != null

    // On Linux, reuse cached uiScale for the same DISPLAY to skip loading libnio/SocketChannel on the critical path,
    // and verify Xft.dpi asynchronously after Frame 1. On first launch or a new DISPLAY, query Xft.dpi synchronously.
    var queriedScaleSync: Int? = null
    val effectiveScale: Double = when {
        scalePreset -> System.getProperty("sun.java2d.uiScale")?.toDoubleOrNull()
            ?: System.getenv("J2D_UISCALE")?.toDoubleOrNull() ?: 1.0
        isLinux && cachedScale != null && cachedScale >= 1 && cachedDisplay == display -> {
            System.setProperty("sun.java2d.uiScale", cachedScale.toString())
            cachedScale.toDouble()
        }
        isLinux -> {
            val s = LinuxEnv.scaleFromXftDpi()
            queriedScaleSync = s ?: 1
            (s ?: 1).toDouble()
        }
        else -> 1.0
    }

    // Now that sun.java2d.uiScale is locked in, warm FontManager + Marlin + glyph strikes in parallel with EDT init.
    thread(name = "desktop-font-warm", isDaemon = true) {
        catching { FastFonts.warm(effectiveScale) }
    }

    // Read account state + cached TSV libraries in parallel with AWT/EDT startup.
    var count = 0
    var loggedIn = false
    var userName: String? = null
    var initialEntries: List<LibraryEntry>? = null
    val prefsDone = CountDownLatch(1)
    thread(name = "desktop-preread", isDaemon = true) {
        try {
            count = App.prefs.accountCount
            loggedIn = App.prefs.loggedIn
            if (loggedIn && count <= 1) {
                userName = App.prefs.currentUserName()
                initialEntries = ListSnapshots.readFastLibraryEntries(listOf(App.prefs.baseUrl, App.prefs.userId))
            }
        } finally {
            prefsDone.countDown()
        }
    }

    // On first Linux launch (no cached window.dark), query portal color-scheme in parallel with a 100 ms bound so a
    // slow/missing portal can never stall startup. On warm launches, paint immediately with cachedDark and verify async.
    val darkRef = AtomicReference(cachedDark ?: false)
    val portalDarkRef = AtomicReference<Boolean?>(null)
    val themeDone = CountDownLatch(1)
    if (isLinux && cachedDark == null) {
        thread(name = "desktop-theme", isDaemon = true) {
            try {
                val res = LinuxEnv.querySystemDarkTheme()
                portalDarkRef.set(res)
                if (res != null) darkRef.set(res)
            } finally {
                themeDone.countDown()
            }
        }
    } else {
        themeDone.countDown()
    }

    SwingUtilities.invokeLater {
        if (isLinux) nameNativeImageWindowClass()
        prefsDone.await()
        val restored = WindowControl.restoreBounds()
        if (isLinux && cachedDark == null) themeDone.await(100, TimeUnit.MILLISECONDS)
        var colors = FastColors.of(darkRef.get())

        val frame = JFrame("finimal").apply {
            defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
            background = colors.surface
            bounds = restored.bounds
            if (restored.centered) setLocationRelativeTo(null)
            if (restored.maximized) extendedState = Frame.MAXIMIZED_BOTH
        }
        val control = WindowControl(frame)

        var fastLibraries: LibrariesFastPanel? = null
        var fastLogin: LoginFastPanel? = null
        var fastAccounts: AccountsFastPanel? = null
        var disposeCompose: (() -> Unit)? = null
        var composeMounted = false
        var composePrepared = false
        var postPaintStarted = false

        fun disposeFastPanels() {
            fastLibraries?.dispose(); fastLibraries = null
            fastLogin?.dispose(); fastLogin = null
            fastAccounts?.dispose(); fastAccounts = null
        }

        fun applyDarkTheme(nextDark: Boolean) {
            if (nextDark == colors.dark) return
            colors = FastColors.of(nextDark)
            frame.background = colors.surface
            fastLibraries?.updateColors(colors)
            fastAccounts?.updateColors(colors)
        }

        fun startPostFirstFrameWork() {
            if (postPaintStarted) return
            postPaintStarted = true
            control.attachListeners()
            fastLibraries?.attachShortcuts()

            // The mouse's back button acts like Esc. X11 numbers it 8, after the wheel's 4 to 7, so Java reports
            // button 6 on Linux and 4 elsewhere. Compose knows only buttons 1 to 5, so listen to AWT instead.
            val backButton = if (isLinux) 6 else 4
            Toolkit.getDefaultToolkit().addAWTEventListener({ e ->
                if (e.id == MouseEvent.MOUSE_PRESSED && (e as MouseEvent).button == backButton) pressEscape()
            }, AWTEvent.MOUSE_EVENT_MASK)

            fastLibraries?.startRefresh()

            thread(name = "desktop-post-paint", isDaemon = true, priority = Thread.NORM_PRIORITY - 1) {
                catching {
                    val bytes = Thread.currentThread().contextClassLoader.getResourceAsStream("finimal.png")?.use { it.readAllBytes() }
                    if (bytes != null) {
                        val img = Toolkit.getDefaultToolkit().createImage(bytes)
                        SwingUtilities.invokeLater { frame.iconImage = img }
                    }
                }
                if (isLinux) {
                    // Refresh cached Xft.dpi scale and D-Bus dark mode off the critical path.
                    catching {
                        val freshScale = queriedScaleSync ?: if (!scalePreset) LinuxEnv.queryXftScale() ?: 1 else null
                        val freshDark = portalDarkRef.get() ?: LinuxEnv.querySystemDarkTheme()
                        if (freshScale != null || freshDark != null) {
                            store.edit {
                                if (freshScale != null) {
                                    put("window.uiScale", freshScale)
                                    put("window.uiScaleDisplay", display)
                                }
                                if (freshDark != null) put("window.dark", freshDark)
                            }
                        }
                        if (freshDark != null) {
                            SwingUtilities.invokeLater { if (!composeMounted) applyDarkTheme(freshDark) }
                        }
                    }
                } else if (os.startsWith("Windows")) {
                    catching { refreshWindowsDarkPref() }
                }
                // Warm Coil, Skiko, FontMgr, and finally libmpv sequentially so glibc/Win32 loader locks never contend.
                ComposeHost.warmInBackground(effectiveScale.toFloat())
                // Only measured on Linux (X11/XWayland); elsewhere the first click still attaches the panel.
                if (isLinux) catching {
                    SwingUtilities.invokeAndWait {
                        val fast = fastLibraries
                        if (!composeMounted && fast != null && frame.contentPane === fast) {
                            ComposeHost.prepare(frame, fast)
                            composePrepared = true
                        }
                    }
                }
                Mpv.warmLibrary()
            }
        }

        fun mountCompose(initialStack: List<Screen>?) {
            if (composeMounted) return
            composeMounted = true
            disposeFastPanels()
            disposeCompose = ComposeHost.mount(frame, control, initialStack)
        }

        fun showFastLibraries(refreshNow: Boolean = false, entries: List<LibraryEntry>? = null, name: String? = null, initial: Boolean = false) {
            disposeFastPanels()
            val resolvedEntries = entries ?: if (refreshNow) {
                ListSnapshots.readFastLibraryEntries(listOf(App.prefs.baseUrl, App.prefs.userId))
            } else {
                null
            }
            val panel = LibrariesFastPanel(
                colors = colors,
                initialEntries = resolvedEntries,
                initialUserName = name ?: App.prefs.currentUserName(),
                onFirstPaint = ::startPostFirstFrameWork,
                onNavigate = { target -> mountCompose(listOf(Screen.Libraries, target)) },
                onSessionExpired = { mountCompose(listOf(Screen.Login)) },
            )
            if (!initial) panel.attachShortcuts()
            fastLibraries = panel
            frame.contentPane = panel
            if (!initial) {
                frame.revalidate()
                frame.repaint()
            }
            if (refreshNow) panel.startRefresh()
        }

        fun showFastLogin(initial: Boolean = false) {
            disposeFastPanels()
            val panel = LoginFastPanel(
                colors = colors,
                onFirstPaint = ::startPostFirstFrameWork,
                onLoggedIn = { showFastLibraries(refreshNow = true) },
            )
            fastLogin = panel
            frame.contentPane = panel
            if (!initial) {
                frame.revalidate()
                frame.repaint()
            }
        }

        fun showFastAccounts(initial: Boolean = false) {
            disposeFastPanels()
            val panel = AccountsFastPanel(
                colors = colors,
                onFirstPaint = ::startPostFirstFrameWork,
                onPickedUnpinned = { account ->
                    AppCache.clear()
                    App.prefs.switchTo(account)
                    App.sessionExpired = false
                    App.expiredUserName = null
                    showFastLibraries(refreshNow = true)
                },
                onOpenCompose = { stack -> mountCompose(stack) },
            )
            fastAccounts = panel
            frame.contentPane = panel
            if (!initial) {
                frame.revalidate()
                frame.repaint()
            }
        }

        frame.addWindowListener(object : WindowAdapter() {
            override fun windowClosing(e: WindowEvent) {
                // Hide the window at once for instant perceived close, then let Compose's DisposableEffect
                // (reportStop + mpv.close) land before exiting the JVM.
                frame.isVisible = false
                disposeFastPanels()
                disposeCompose?.invoke()
                control.dispose()
                frame.dispose()
                // Once a ComposePanel has made a GL context, exiting here deadlocks now and then: libGLX's exit handler
                // waits for the X display lock, which the toolkit thread holds while it reports an error about the
                // window just disposed. Exiting a moment later from another thread lets the toolkit settle first.
                if (composeMounted || composePrepared) {
                    thread(name = "desktop-shutdown", isDaemon = false) {
                        catching { Thread.sleep(250) }
                        exitProcess(0)
                    }
                } else {
                    exitProcess(0)
                }
            }
        })

        when {
            count > 1 || (!loggedIn && count > 0) -> showFastAccounts(initial = true)
            loggedIn -> showFastLibraries(entries = initialEntries, name = userName, initial = true)
            else -> showFastLogin(initial = true)
        }
        frame.isVisible = true
    }
}

/**
 * AWT names the X11 window class after the bottom frame of the stack that creates the toolkit: MainKt.main on a JVM,
 * which the desktop entries' StartupWMClass matches. A native image calls main through a generated method handle class
 * whose name changes between builds, so give the window the JVM's name. Needs the toolkit to exist and no window yet.
 */
private fun nameNativeImageWindowClass() {
    if (System.getProperty("org.graalvm.nativeimage.imagecode") == null) return
    // The native-image build opens sun.awt.X11 (tools/native-image/build-native.sh).
    catching {
        val field = Toolkit.getDefaultToolkit().javaClass.getDeclaredField("awtAppClassName")
        field.isAccessible = true
        field.set(null, "com-zakius-finimal-desktop-MainKt")
    }
}

private fun refreshWindowsDarkPref() {
    val p = ProcessBuilder(
        "reg", "query",
        "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize",
        "/v", "AppsUseLightTheme",
    ).redirectErrorStream(true).start()
    val out = p.inputStream.bufferedReader().readText()
    if (p.waitFor() == 0) {
        val dark = out.contains("0x0")
        DesktopPlatform.store.edit { put("window.dark", dark) }
    }
}

private fun pressEscape() {
    val kfm = KeyboardFocusManager.getCurrentKeyboardFocusManager()
    val target = kfm.focusOwner ?: kfm.activeWindow ?: return
    val now = System.currentTimeMillis()
    for (id in listOf(KeyEvent.KEY_PRESSED, KeyEvent.KEY_RELEASED)) {
        kfm.dispatchKeyEvent(KeyEvent(target, id, now, 0, KeyEvent.VK_ESCAPE, KeyEvent.CHAR_UNDEFINED))
    }
}

/**
 * Headless training entry point invoked by the `.rpm` / `.deb` post-install hook (`finimal --train-aot`) to
 * pre-build the local Project Leyden AOT cache (Java 25+) or AppCDS archive (Java 21–24) so even the very first
 * launch after installing or upgrading starts at full speed. Touches only a temporary file, never user config.
 */
private fun trainAot(): Int = try {
    System.setProperty("java.awt.headless", "true")
    System.setProperty("sun.awt.noerasebackground", "true")
    val tmp = java.io.File.createTempFile("finimal-train-", ".json")
    try {
        tmp.writeText("""{"baseUrl":"http://localhost:8096","token":"t","userId":"00000000-0000-0000-0000-000000000001","userName":"User","accountCount":1,"window.dark":true,"window.uiScale":1,"accounts":"[{\"userId\":\"00000000-0000-0000-0000-000000000001\",\"name\":\"User\",\"token\":\"t\"}]"}""")
        val store = com.zakius.finimal.JsonFileStore(tmp)
        val prefs = com.zakius.finimal.Prefs(store)
        prefs.accountCount
        prefs.currentUserName()
        prefs.accounts()
        App.sha1Hex("http://localhost:8096\u000000000000-0000-0000-0000-000000000001")
        LinuxEnv.parseXftDpi("Xft.dpi: 192\n")
        WindowControl.fit(java.awt.Rectangle(0, 0, 1280, 800), false, java.awt.Rectangle(0, 0, 1920, 1080), listOf(java.awt.Rectangle(0, 0, 1920, 1080)))
        // Pre-link Swing frame & event-queue classes without instantiating a native display peer.
        listOf(
            "javax.swing.JFrame",
            "javax.swing.JRootPane",
            "javax.swing.JLayeredPane",
            "javax.swing.JPanel",
            "javax.swing.SwingUtilities",
            "javax.swing.RepaintManager",
            "javax.swing.Timer",
        ).forEach { catching { Class.forName(it) } }
        // Warm Java2D, FontManager, Marlin, and Swing FastStart rendering without requiring an X11 display.
        FastFonts.warm(1.0)
        FastFonts.warm(2.0)
        val darkColors = FastColors.of(true)
        val lightColors = FastColors.of(false)
        val dummyEntries = listOf(
            LibraryEntry("00000000-0000-0000-0000-000000000001", "Movies"),
            LibraryEntry("00000000-0000-0000-0000-000000000002", "Shows"),
        )
        val libPanel = LibrariesFastPanel(darkColors, dummyEntries, "User", {}, {}, {})
        libPanel.setSize(640, 400)
        val img = java.awt.image.BufferedImage(640, 400, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        try {
            libPanel.paint(g)
            libPanel.updateColors(lightColors)
            libPanel.paint(g)
        } finally {
            g.dispose()
        }
        libPanel.dispose()
    } finally {
        tmp.delete()
    }
    0
} catch (e: Throwable) {
    System.err.println("finimal --train-aot failed: $e")
    1
}
