package finimal.core

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * How long a demand outlives its connection. A player often closes a request and asks for the same chunk again a moment
 * later, and without a demand the chunk's fetch would be cancelled and start over. A newer demand goes first anyway.
 */
private const val REOPEN_GRACE_MS = 100L

/**
 * Serves [Scratch] entries over HTTP on the loopback interface, so any player can stream from the chunks on disk.
 * Each request opens a reader [Scratch.Demand], and the filler fetches [ahead] bytes beyond what was sent. The path
 * carries a random token because other apps on the device can reach a loopback port too.
 */
class ScratchServer(private val scratch: () -> Scratch, private val ahead: Long = 64L * 1024 * 1024, private val waitMs: Long = 20_000) : Closeable {
    // Not getLoopbackAddress(), which on Android can be ::1, and the 127.0.0.1 in [url] doesn't reach that.
    private val socket = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val token = UUID.randomUUID().toString()
    private val clientNum = AtomicInteger(0)
    private val pool = Executors.newCachedThreadPool { task ->
        Thread(task, "scratch-client-${clientNum.incrementAndGet()}").apply { isDaemon = true }
    }

    init {
        thread(name = "scratch-server", isDaemon = true) {
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (e: IOException) {
                    break
                }
                try {
                    pool.execute {
                        // The player often hangs up mid-body, on a seek or after probing the index at the end. Swallow it,
                        // because on Android an exception escaping a thread kills the app.
                        try {
                            client.use(::serve)
                        } catch (e: IOException) {
                        }
                    }
                } catch (e: java.util.concurrent.RejectedExecutionException) {
                    catching { client.close() }
                }
            }
        }
    }

    /** Works only for an entry whose [Scratch.Entry.source] is set. */
    fun url(key: String) = "http://127.0.0.1:${socket.localPort}/$token/$key"

    override fun close() {
        socket.close()
        pool.shutdownNow()
    }

    /**
     * A thread waiting for bytes doesn't notice that the player hung up, and its [demand] would keep the filler fetching
     * for nobody. So another one reads the connection: the player sends nothing more, and the read ends when it hangs up
     * or [client] is closed. A client that closes only its sending side looks the same and gets no more bytes; neither
     * mpv nor OkHttp does that.
     */
    private fun dropOnHangUp(client: Socket, demand: Scratch.Demand) {
        client.soTimeout = 0
        catching {
            pool.execute {
                catching {
                    val input = client.getInputStream()
                    var byte = input.read()
                    while (byte >= 0) byte = input.read()
                }
                catching { Thread.sleep(REOPEN_GRACE_MS) }
                demand.close()
            }
        }
    }

    private fun serve(client: Socket) {
        client.tcpNoDelay = true
        client.soTimeout = 30_000
        val input = client.getInputStream().bufferedReader(Charsets.ISO_8859_1)
        val request = input.readLine()?.split(' ') ?: return
        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = input.readLine()
            if (line == null || line.isEmpty()) break
            headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':').trim()
        }
        val out = client.getOutputStream()
        fun respond(status: String, vararg lines: String) {
            val head = listOf("HTTP/1.1 $status", *lines, "Connection: close", "", "").joinToString("\r\n")
            out.write(head.toByteArray())
        }
        val method = request.getOrNull(0)
        val target = request.getOrNull(1)
        val key = if (target != null && target.startsWith("/$token/")) target.substringAfter("/$token/") else null
        val badMethod = method != "GET" && method != "HEAD"
        if (key == null || key.isEmpty() || '/' in key || badMethod) {
            return respond("404 Not Found", "Content-Length: 0")
        }
        val entry = try {
            scratch().entry(key)
        } catch (e: IllegalStateException) {
            return respond("404 Not Found", "Content-Length: 0")
        }
        val rangeHeader = headers["range"]
        val range = if (rangeHeader != null) Regex("bytes=(\\d+)-(\\d*)").matchEntire(rangeHeader) else null
        val from = if (range != null) range.groupValues[1].toLong() else 0L
        val demand = try {
            entry.demand(from, ahead, Scratch.Priority.READ)
        } catch (e: IllegalStateException) {
            return respond("404 Not Found", "Content-Length: 0")
        }
        demand.use {
            dropOnHangUp(client, demand)
            val length = try {
                entry.awaitLength(waitMs)
            } catch (e: HttpStatus) {
                return respond("${e.code} Upstream", "Content-Length: 0")
            } catch (e: IOException) {
                return respond("504 Gateway Timeout", "Content-Length: 0")
            }
            if (from >= length && length > 0) {
                return respond("416 Range Not Satisfiable", "Content-Range: bytes */$length", "Content-Length: 0")
            }
            val requestedTo = if (range != null) range.groupValues[2].toLongOrNull() else null
            val to = if (requestedTo != null) requestedTo.coerceAtMost(length - 1) else length - 1
            val common = arrayOf("Content-Length: ${to - from + 1}", "Accept-Ranges: bytes", "Content-Type: application/octet-stream")
            if (range != null) {
                respond("206 Partial Content", "Content-Range: bytes $from-$to/$length", *common)
            } else {
                respond("200 OK", *common)
            }
            if (method == "HEAD") return
            val buf = ByteArray(256 * 1024)
            var pos = from
            entry.reader().use { reader ->
                while (pos <= to) {
                    val len = minOf(buf.size.toLong(), to - pos + 1).toInt()
                    val n = try {
                        reader.read(pos, buf, 0, len, waitMs)
                    } catch (e: IOException) {
                        return
                    }
                    if (n < 0) return
                    try {
                        out.write(buf, 0, n)
                    } catch (e: IOException) {
                        Thread.sleep(REOPEN_GRACE_MS)
                        return
                    }
                    pos += n
                    demand.moveTo(pos)
                }
            }
            out.flush()
        }
    }
}
