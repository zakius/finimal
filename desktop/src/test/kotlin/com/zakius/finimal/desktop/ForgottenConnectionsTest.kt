package com.zakius.finimal.desktop

import com.sun.net.httpserver.HttpServer
import com.zakius.finimal.App
import com.zakius.finimal.ForgottenConnections
import com.zakius.finimal.IDLE_CONNECTION_MS
import java.io.IOException
import java.io.InterruptedIOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request

class ForgottenConnectionsTest {
    private val silentAsked = CountDownLatch(1)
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
            end.await(30, TimeUnit.SECONDS)
            exchange.close()
        }
        createContext("/silent") { exchange ->
            silentAsked.countDown()
            end.await(30, TimeUnit.SECONDS)
            exchange.close()
        }
        start()
    }

    // The tests on App.http count idle connections only: other test classes share its pool, and the SDK leaves the
    // connection of an HTTP error in use until it is garbage collected.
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

    private fun Thread.finish() {
        join(10_000)
        assertFalse(isAlive, "a test thread is stuck")
    }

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
        assertEquals(0, App.http.connectionPool.idleConnectionCount())
    }

    @Test fun aCallTimeoutClosesThemToo() {
        openTwo(App.http)
        val impatient = App.http.newBuilder().callTimeout(200, TimeUnit.MILLISECONDS).build()
        assertFailsWith<IOException> { impatient.newCall(request("/silent").build()).execute() }
        assertEquals(0, App.http.connectionPool.idleConnectionCount())
    }

    @Test fun aCancelledCallLeavesTheIdleConnections() {
        openTwo(App.http)
        val call = App.http.newCall(request("/silent").build())
        val canceller = thread { if (silentAsked.await(10, TimeUnit.SECONDS)) call.cancel() }
        assertFailsWith<IOException> { call.execute() }
        canceller.finish()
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

    /** Reads the answer to [request] on a thread that is interrupted by then, and returns the failure. */
    private fun interruptedRead(client: OkHttpClient, request: Request): Throwable? {
        var failure: Throwable? = null
        thread {
            failure = finimal.core.catching {
                client.newCall(request).execute().use {
                    Thread.currentThread().interrupt()
                    it.body!!.bytes()
                }
            }.exceptionOrNull()
        }.finish()
        return failure
    }

    @Test fun anInterruptedReadLeavesTheIdleConnections() {
        openTwo(App.http)
        assertIs<InterruptedIOException>(interruptedRead(App.http, request("/slow-body").build()))
        assertEquals(1, App.http.connectionPool.idleConnectionCount())
    }

    @Test fun anInterruptedHttp2ReadLeavesTheIdleConnections() {
        openTwo(App.http)
        val http2 = listOf(Protocol.H2_PRIOR_KNOWLEDGE)
        MockWebServer().use { server ->
            server.protocols = http2
            server.enqueue(MockResponse.Builder().body("ok").bodyDelay(10, TimeUnit.SECONDS).build())
            server.start()
            val client = App.http.newBuilder().protocols(http2).build()
            assertIs<InterruptedIOException>(interruptedRead(client, Request.Builder().url(server.url("/")).build()))
            // The two to the other server, and perhaps the one the read was on.
            assertTrue(App.http.connectionPool.idleConnectionCount() >= 2)
        }
    }

    /** Sockets that wait in close, as a dead TLS 1.3 connection does in the JDK. */
    private inner class StuckSockets : SocketFactory() {
        @Volatile var stuck = true
        override fun createSocket(): Socket = if (!stuck) Socket() else object : Socket() {
            override fun close() {
                end.await(30, TimeUnit.SECONDS)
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
}
