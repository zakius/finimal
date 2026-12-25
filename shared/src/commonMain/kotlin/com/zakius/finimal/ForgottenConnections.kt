package com.zakius.finimal

import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import kotlin.math.abs
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.EventListener

/**
 * Servers close an idle connection themselves, nginx after 75 s and Jellyfin after 130 s. Past this limit the next
 * request would need a new connection anyway, except in the last 10 s before Jellyfin's own limit.
 */
const val IDLE_CONNECTION_MS = 120_000L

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
        if (abs(now - lastCall) > IDLE_CONNECTION_MS) dropIdle()
        // Only now, so that a call starting meanwhile waits for the dead connections to be gone too.
        lastCall = now
    }

    // All timeouts are InterruptedIOExceptions, and so is a read on an interrupted thread, which okio names "interrupted".
    // A cancelled call, such as a poster scrolled past, fails with another exception.
    override fun callFailed(call: Call, ioe: IOException) {
        if (ioe is InterruptedIOException && ioe.message != "interrupted") dropIdle()
    }

    /**
     * Takes the connections that are idle now out of the pool, usually in under a millisecond. Closing a dead TLS 1.3
     * connection waits for the server's goodbye until the read timeout, and evictAll closes one after another, taking
     * each out of the pool just before. So as many threads as there are connections run it: each gets stuck on one at
     * most, with that one out of the pool.
     */
    private fun dropIdle() {
        val closers = List(pool.idleConnectionCount()) { thread(isDaemon = true, name = "drop idle connections") { pool.evictAll() } }
        // One round, with a limit: other calls may keep leaving healthy connections idle, so the count need not reach zero.
        // A dead one is left only if the threads get no CPU for that long. The call may then wait for its timeout, as it
        // would without this.
        val until = System.nanoTime() + DROP_WAIT_NANOS
        while (pool.idleConnectionCount() > 0 && closers.any { it.isAlive } && System.nanoTime() < until) LockSupport.parkNanos(100_000)
    }

    private companion object {
        const val DROP_WAIT_NANOS = 200_000_000L
    }
}
