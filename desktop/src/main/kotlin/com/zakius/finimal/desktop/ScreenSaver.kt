package com.zakius.finimal.desktop

import finimal.core.catching
import java.io.IOException
import java.util.concurrent.Executors

@Suppress("FunctionName")
private interface Kernel32 : com.sun.jna.Library {
    fun SetThreadExecutionState(flags: Int): Int
}

/**
 * Keeps the screen on while a video plays. mpv does this itself only when it has its own window, so the embedded
 * player must do it here. On Linux it uses the desktop portal's Inhibit (which a Flatpak may use), falling back to
 * org.freedesktop.ScreenSaver. On Windows it uses SetThreadExecutionState, which holds only while the thread that set
 * it lives. So everything runs on one worker thread, which also keeps a slow D-Bus from holding up the player.
 */
object ScreenSaver {
    private val worker = Executors.newSingleThreadExecutor { task -> Thread(task, "screensaver").apply { isDaemon = true } }
    private var bus: DBus? = null
    private var release: (() -> Unit)? = null

    fun inhibit(on: Boolean) = worker.execute {
        if (on == (release != null)) return@execute
        if (!on) {
            catching { release?.invoke() }
            release = null
            return@execute
        }
        val held = catching { hold() }
        held.onFailure { e -> System.err.println("finimal: can't keep the screen on: $e") }
        release = held.getOrNull()
    }

    /** For --check-player on Windows. Sets and clears the state on the worker thread as playback would, and throws if it can't. */
    fun checkWindows() {
        if (!System.getProperty("os.name").startsWith("Windows")) return
        worker.submit { hold()!!.invoke() }.get()
    }

    private fun hold(): (() -> Unit)? {
        if (System.getProperty("os.name").startsWith("Windows")) {
            val kernel = com.sun.jna.Native.load("kernel32", Kernel32::class.java)
            val flags = ES_CONTINUOUS or ES_DISPLAY_REQUIRED or ES_SYSTEM_REQUIRED
            check(kernel.SetThreadExecutionState(flags) != 0) { "SetThreadExecutionState failed" }
            return { kernel.SetThreadExecutionState(ES_CONTINUOUS) } // ES_CONTINUOUS alone clears the other flags.
        }
        // The desktop drops an inhibition when the connection that asked for it closes, so the bus stays open.
        val conn = bus ?: DBus.session()
        bus = conn
        return try {
            holdThroughPortal(conn)
        } catch (e: IOException) {
            try {
                holdThroughScreenSaver(conn)
            } catch (e: IOException) {
                // A bus that restarted needs a new connection next time.
                conn.close()
                bus = null
                throw e
            }
        }
    }

    private fun holdThroughPortal(bus: DBus): () -> Unit {
        val portal = "org.freedesktop.portal.Desktop"
        val request = bus.call(portal, "/org/freedesktop/portal/desktop", "org.freedesktop.portal.Inhibit", "Inhibit", "sua{sv}") {
            string("") // no parent window
            uint(INHIBIT_IDLE)
            options("reason", "Playing a video")
        }.path()
        // The inhibition lasts until its request object is closed.
        return { bus.call(portal, request, "org.freedesktop.portal.Request", "Close") }
    }

    private fun holdThroughScreenSaver(bus: DBus): () -> Unit {
        val name = "org.freedesktop.ScreenSaver"
        val cookie = bus.call(name, "/org/freedesktop/ScreenSaver", name, "Inhibit", "ss") {
            string("finimal")
            string("Playing a video")
        }.uint()
        return { bus.call(name, "/org/freedesktop/ScreenSaver", name, "UnInhibit", "u") { uint(cookie) } }
    }
}

private const val ES_CONTINUOUS = 0x80000000.toInt()
private const val ES_DISPLAY_REQUIRED = 0x2
private const val ES_SYSTEM_REQUIRED = 0x1
private const val INHIBIT_IDLE = 8
