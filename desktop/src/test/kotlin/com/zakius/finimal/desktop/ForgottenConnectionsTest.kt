package com.zakius.finimal.desktop

import com.sun.net.httpserver.HttpServer
import com.zakius.finimal.App
import com.zakius.finimal.ForgottenConnections
import com.zakius.finimal.IDLE_CONNECTION_MS
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

class ForgottenConnectionsTest {
    private val silentRequests = CopyOnWriteArrayList<String>()
    private val silentAsked = CountDownLatch(1)
    private val slowBody = CountDownLatch(1)
    private val end = CountDownLatch(1)
    private val origin = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        executor = Executors.newCachedThreadPool()
        createContext("/ok") { exchange ->
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.write("ok".toByteArray())
            exchange.close()
        }
        createContext("/slow-body") { exchange ->
            exchange.sendResponseHeaders(200, 2)
            exchange.responseBody.write("o".toByteArray())
            exchange.responseBody.flush()
            slowBody.countDown()
            end.await()
            exchange.close()
        }
        createContext("/silent") { exchange ->
            silentRequests += exchange.requestMethod
            silentAsked.countDown()
            end.await()
            exchange.close()
        }
        start()
    }

    @BeforeTest fun start() {
        App.platform = DesktopPlatform
        App.http.connectionPool.evictAll()
    }

    @AfterTest fun stop() {
        end.countDown()
        origin.stop(0)
        App.http.connectionPool.evictAll()
    }

    private fun request(path: String) = Request.Builder().url("http://127.0.0.1:${origin.address.port}$path")

    /** Leaves two idle connections in the pool of [client]. */
    private fun openTwo(client: OkHttpClient) {
        val first = client.newCall(request("/ok").build()).execute()
        // Its connection stays in use until it is closed, so the second call opens another.
        client.newCall(request("/ok").build()).execute().close()
        first.close()
        assertEquals(2, client.connectionPool.idleConnectionCount())
    }

    @Test fun aTimeoutClosesTheOtherIdleConnections() {
        openTwo(App.http)
        val impatient = App.http.newBuilder().readTimeout(200, TimeUnit.MILLISECONDS).build()
        assertFailsWith<IOException> { impatient.newCall(request("/silent").build()).execute() }
        assertEquals(0, App.http.connectionPool.connectionCount())
    }

    @Test fun aCallTimeoutClosesThemToo() {
        openTwo(App.http)
        val impatient = App.http.newBuilder().callTimeout(200, TimeUnit.MILLISECONDS).build()
        assertFailsWith<IOException> { impatient.newCall(request("/silent").build()).execute() }
        assertEquals(0, App.http.connectionPool.connectionCount())
    }

    @Test fun aPushThatTimesOutIsNotSentAgain() {
        openTwo(App.http)
        val impatient = App.http.newBuilder().readTimeout(200, TimeUnit.MILLISECONDS).build()
        val push = request("/silent").post("{}".toRequestBody()).build()
        assertFailsWith<IOException> { impatient.newCall(push).execute() }
        assertEquals(listOf("POST"), silentRequests.toList())
    }

    @Test fun aCancelledCallLeavesTheIdleConnections() {
        openTwo(App.http)
        val call = App.http.newCall(request("/silent").build())
        val canceller = thread { silentAsked.await(); call.cancel() }
        assertFailsWith<IOException> { call.execute() }
        canceller.join()
        assertEquals(1, App.http.connectionPool.idleConnectionCount())
    }

    @Test fun theFirstCallAfterASleepOpensANewConnection() {
        var now = 0L
        val pool = ConnectionPool()
        val client = OkHttpClient.Builder().connectionPool(pool).eventListener(ForgottenConnections(pool) { now }).build()
        openTwo(client)
        now += IDLE_CONNECTION_MS
        client.newCall(request("/ok").build()).execute().close()
        assertEquals(2, pool.connectionCount())
        now += IDLE_CONNECTION_MS + 1
        client.newCall(request("/ok").build()).execute().close()
        assertEquals(1, pool.connectionCount())
        pool.evictAll()
    }

    @Test fun anInterruptedReadLeavesTheIdleConnections() {
        openTwo(App.http)
        var failure: Throwable? = null
        val reader = thread {
            failure = finimal.core.catching { App.http.newCall(request("/slow-body").build()).execute().use { it.body!!.bytes() } }.exceptionOrNull()
        }
        slowBody.await()
        reader.interrupt()
        end.countDown()
        reader.join()
        assertEquals("interrupted", failure?.message)
        assertEquals(1, App.http.connectionPool.idleConnectionCount())
    }

    /** Sockets that wait in close, as a dead TLS 1.3 connection does in the JDK. */
    private inner class StuckSockets : SocketFactory() {
        @Volatile var stuck = true
        val healthy = AtomicInteger()
        override fun createSocket(): Socket = if (!stuck) Socket().also { healthy.incrementAndGet() } else object : Socket() {
            override fun close() {
                end.await()
                super.close()
            }
        }
        override fun createSocket(host: String?, port: Int) = error("unused")
        override fun createSocket(host: String?, port: Int, local: InetAddress?, localPort: Int) = error("unused")
        override fun createSocket(host: InetAddress?, port: Int) = error("unused")
        override fun createSocket(host: InetAddress?, port: Int, local: InetAddress?, localPort: Int) = error("unused")
    }

    @Test fun deadConnectionsThatTakeLongToCloseHoldUpNoCall() {
        var now = 0L
        val pool = ConnectionPool()
        val sockets = StuckSockets()
        val client = OkHttpClient.Builder().connectionPool(pool).socketFactory(sockets)
            .eventListener(ForgottenConnections(pool) { now }).build()
        openTwo(client)
        sockets.stuck = false
        now += IDLE_CONNECTION_MS + 1
        val done = CountDownLatch(1)
        thread {
            client.newCall(request("/ok").build()).execute().close()
            done.countDown()
        }
        assertTrue(done.await(10, TimeUnit.SECONDS), "the call waited for a dead connection to close")
        assertEquals(1, pool.connectionCount())
        end.countDown()
        pool.evictAll()
    }

    @Test fun connectionsThatKeepBecomingIdleDoNotHoldUpACall() {
        var now = 0L
        val pool = ConnectionPool(16, 5, TimeUnit.MINUTES)
        val sockets = StuckSockets()
        val client = OkHttpClient.Builder().connectionPool(pool).socketFactory(sockets)
            .eventListener(ForgottenConnections(pool) { now }).build()
        openTwo(client)
        sockets.stuck = false
        // Share the pool but not the listener, as calls already under way do. Each leaves up to 3 connections idle at a time.
        val others = client.newBuilder().eventListener(EventListener.NONE).build()
        val stop = AtomicBoolean()
        val busy = List(4) {
            thread {
                while (!stop.get()) List(3) { others.newCall(request("/ok").build()).execute() }.forEach { it.close() }
            }
        }
        while (sockets.healthy.get() < 12) Thread.sleep(1)
        val opened = sockets.healthy.get()
        now += IDLE_CONNECTION_MS + 1
        val start = System.nanoTime()
        client.newCall(request("/ok").build()).execute().close()
        val tookMs = (System.nanoTime() - start) / 1_000_000
        val reopened = sockets.healthy.get() - opened
        stop.set(true)
        busy.forEach { it.join() }
        println("a call among busy connections took $tookMs ms, $reopened connections opened meanwhile")
        assertTrue(tookMs < 5_000, "the call took $tookMs ms")
        end.countDown()
        pool.evictAll()
    }
}
