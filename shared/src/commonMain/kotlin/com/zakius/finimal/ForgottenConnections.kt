package com.zakius.finimal

import java.io.IOException
import java.io.InterruptedIOException
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.EventListener

/** Shorter than servers keep an idle connection: nginx closes it after 75 s, Jellyfin after 130 s. */
const val IDLE_CONNECTION_MS = 60_000L

/**
 * Closes idle connections that the network may have dropped without telling this side, as a router, a VPN or a suspend
 * does. A request sent on one waits for its whole timeout (30 s for a list), and each request after it would take the
 * next dead one. Only idle connections close, so the worst a wrong guess costs is a new handshake.
 */
class ForgottenConnections(
    private val pool: ConnectionPool,
    private val wallClock: () -> Long = System::currentTimeMillis,
) : EventListener() {
    @Volatile private var lastCall = wallClock()

    // The pool measures idle time on a clock that stands still while a Linux or Android device sleeps.
    override fun callStart(call: Call) {
        val now = wallClock()
        if (now - lastCall !in 0..IDLE_CONNECTION_MS) pool.evictAll()
        lastCall = now
    }

    // All timeouts are InterruptedIOExceptions. A cancelled call, such as a poster scrolled past, fails with another one.
    override fun callFailed(call: Call, ioe: IOException) {
        if (ioe is InterruptedIOException) pool.evictAll()
    }
}
