package com.zakius.finimal

import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import kotlin.math.abs
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.EventListener

/**
 * Servers close an idle connection themselves, by default nginx after 75 s, Jellyfin after 130 s, Traefik after 180 s
 * and Caddy after 5 min. Between this limit and the server's own, the next request pays for a new connection.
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

    // Connect, read and write timeouts are SocketTimeoutExceptions, and a call timeout is an InterruptedIOException named
    // "timeout". A read on an interrupted thread, such as a list left behind or a seek, is an InterruptedIOException too,
    // named "interrupted" on HTTP/1.1 and nothing on HTTP/2.
    override fun callFailed(call: Call, ioe: IOException) {
        if (ioe is SocketTimeoutException || (ioe is InterruptedIOException && ioe.message == "timeout")) dropIdle()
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
