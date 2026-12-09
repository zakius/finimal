package com.zakius.finimal.desktop

import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import finimal.core.catching
import java.awt.Frame
import java.awt.GraphicsEnvironment
import java.awt.KeyEventDispatcher
import java.awt.KeyboardFocusManager
import java.awt.Rectangle
import java.awt.Toolkit
import java.awt.event.ComponentAdapter
import java.awt.event.ComponentEvent
import java.awt.event.KeyEvent
import java.awt.event.WindowStateListener
import javax.swing.JFrame
import javax.swing.SwingUtilities
import javax.swing.Timer

/** Restored window bounds and placement, computed with pure AWT (no Compose imports on startup). */
data class RestoredWindow(val bounds: Rectangle, val maximized: Boolean, val centered: Boolean)

class WindowControl(val frame: JFrame) {
    var title: String = "finimal"
        set(value) {
            field = value
            if (SwingUtilities.isEventDispatchThread()) frame.title = value
            else SwingUtilities.invokeLater { frame.title = value }
        }

    /** The player's key handler, which sees every key in the active window first. */
    @Volatile var keys: ((KeyEvent) -> Boolean)? = null

    private var beforeFullscreenMaximized = false
    private var attached = false

    @Volatile private var _fullscreen = false
    @Volatile private var _fullscreenState: MutableState<Boolean>? = null
    val fullscreen: Boolean
        get() {
            val s = _fullscreenState ?: mutableStateOf(_fullscreen).also { _fullscreenState = it }
            return s.value
        }

    private var saveTimer: Timer? = null

    private val keyDispatcher = KeyEventDispatcher { e ->
        val handler = keys
        if (handler != null && KeyboardFocusManager.getCurrentKeyboardFocusManager().activeWindow === frame) {
            handler(e)
        } else {
            false
        }
    }

    /** Attaches listeners and key dispatcher after the first frame paints so startup avoids Swing Timer/KFM work and spurious initial saves. */
    fun attachListeners() {
        if (attached) return
        attached = true
        KeyboardFocusManager.getCurrentKeyboardFocusManager().addKeyEventDispatcher(keyDispatcher)
        frame.addComponentListener(object : ComponentAdapter() {
            override fun componentMoved(e: ComponentEvent) = scheduleSave()
            override fun componentResized(e: ComponentEvent) = scheduleSave()
        })
        frame.addWindowStateListener(WindowStateListener { scheduleSave() })
    }

    private fun scheduleSave() {
        if (_fullscreen) return
        val timer = saveTimer ?: Timer(500) { save() }.apply { isRepeats = false }.also { saveTimer = it }
        timer.restart()
    }

    fun setFullscreen(on: Boolean) {
        if (on == _fullscreen) return
        val run = {
            if (on != _fullscreen) {
                val device = frame.graphicsConfiguration.device
                if (on) {
                    beforeFullscreenMaximized = (frame.extendedState and Frame.MAXIMIZED_BOTH) != 0
                    _fullscreen = true
                    _fullscreenState?.value = true
                    device.fullScreenWindow = frame
                } else {
                    _fullscreen = false
                    _fullscreenState?.value = false
                    if (device.fullScreenWindow === frame) device.fullScreenWindow = null
                    // Return to maximized if it was maximized, not to the older floating size. Go through floating first,
                    // because on X11 a fullscreen window told to maximize right away stays fullscreen.
                    frame.extendedState = Frame.NORMAL
                    if (beforeFullscreenMaximized) {
                        Timer(150) {
                            if (!_fullscreen && frame.extendedState == Frame.NORMAL) {
                                frame.extendedState = Frame.MAXIMIZED_BOTH
                            }
                        }.apply { isRepeats = false }.start()
                    }
                }
            }
        }
        if (SwingUtilities.isEventDispatchThread()) run() else SwingUtilities.invokeLater(run)
    }

    fun toggleFullscreen() = setFullscreen(!_fullscreen)

    fun dispose() {
        val pending = saveTimer?.isRunning == true
        saveTimer?.stop()
        if (pending) save()
        if (attached) {
            attached = false
            KeyboardFocusManager.getCurrentKeyboardFocusManager().removeKeyEventDispatcher(keyDispatcher)
        }
    }

    /** Remembers the floating bounds and whether the window was maximized. Fullscreen is the player's business and is never restored. */
    fun save() {
        if (_fullscreen) return
        val maximized = (frame.extendedState and Frame.MAXIMIZED_BOTH) != 0
        val bounds = frame.bounds
        store.edit {
            if (maximized) {
                put("window.maximized", true)
            } else {
                put("window.maximized", false)
                put("window.width", bounds.width)
                put("window.height", bounds.height)
                put("window.x", bounds.x)
                put("window.y", bounds.y)
            }
        }
    }

    companion object {
        private val store get() = DesktopPlatform.store

        /**
         * Restores where and how big the window was when it last moved. The first time, or if that is off-screen,
         * it is centred at 1280×800. Matches [saved] against raw monitor bounds first so `Toolkit.getScreenInsets`
         * (which walks top-level X11 windows) runs at most once.
         */
        fun restoreBounds(): RestoredWindow {
            fun int(key: String) = (store[key] as Number?)?.toInt()
            val savedX = int("window.x")
            val savedY = int("window.y")
            val placed = savedX != null && savedY != null
            val saved = Rectangle(savedX ?: 0, savedY ?: 0, int("window.width") ?: 1280, int("window.height") ?: 800)
            val maximized = store["window.maximized"] == true
            val bounds = catching {
                val ge = GraphicsEnvironment.getLocalGraphicsEnvironment()
                val configs = ge.screenDevices.map { it.defaultConfiguration }
                val target = if (placed) configs.firstOrNull { it.bounds.intersects(saved) } else null
                val chosen = target ?: ge.defaultScreenDevice.defaultConfiguration
                val b = chosen.bounds
                val i = Toolkit.getDefaultToolkit().getScreenInsets(chosen)
                val area = Rectangle(b.x + i.left, b.y + i.top, b.width - i.left - i.right, b.height - i.top - i.bottom)
                fit(saved, target != null, area, listOf(area))
            }.getOrNull() // Fails when headless.
            return RestoredWindow(bounds ?: saved, maximized, centered = bounds == null)
        }

        /**
         * Fits [saved] into the free area (minus taskbars and panels) of the screen it overlaps. If it overlaps no screen,
         * for example because a monitor was unplugged, or has no saved position, it is centred on the main screen.
         * Without this, a smaller monitor than last time, or a 768 px laptop, would leave the window's bottom under the taskbar.
         */
        fun fit(saved: Rectangle, placed: Boolean, main: Rectangle, screens: List<Rectangle>): Rectangle {
            val screen = screens.firstOrNull { placed && it.intersects(saved) }
            val area = screen ?: main
            val w = saved.width.coerceAtMost(area.width)
            val h = saved.height.coerceAtMost(area.height)
            if (screen == null) return Rectangle(area.x + (area.width - w) / 2, area.y + (area.height - h) / 2, w, h)
            val x = saved.x.coerceIn(area.x, area.x + area.width - w)
            val y = saved.y.coerceIn(area.y, area.y + area.height - h)
            return Rectangle(x, y, w, h)
        }
    }
}
