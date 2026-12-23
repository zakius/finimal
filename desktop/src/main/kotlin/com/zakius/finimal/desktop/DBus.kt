package com.zakius.finimal.desktop

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets
import java.util.HexFormat

/**
 * A connection to the D-Bus session bus that only makes method calls, one at a time. Finimal makes five, and dbus-java for
 * them would add 1.5 MB to the native image.
 */
internal class DBus private constructor(private val channel: SocketChannel) : Closeable {
    private val selector = Selector.open()
    private val key = channel.register(selector, SelectionKey.OP_READ)
    private var serial = 0
    private var deadline = 0L

    override fun close() {
        selector.close()
        channel.close()
    }

    /** Calls a method and waits up to [TIMEOUT_MS] for its reply. An error reply throws. */
    fun call(dest: String, path: String, iface: String, member: String, signature: String? = null, body: Writer.() -> Unit = {}): Reply {
        serial++
        deadline = System.nanoTime() + TIMEOUT_MS * 1_000_000
        write(message(serial, path, iface, member, dest, signature, Writer().apply(body).toByteArray()))
        while (true) {
            val header = read(16)
            val order = if (header[0].toInt().toChar() == 'B') ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
            val h = ByteBuffer.wrap(header).order(order)
            val bodyLength = h.getInt(4)
            val fieldsLength = h.getInt(12)
            if (fieldsLength !in 0..MAX_LENGTH || bodyLength !in 0..MAX_LENGTH) throw IOException("D-Bus: bad message")
            val fields = headerFields(read(fieldsLength + padding(16 + fieldsLength, 8)), fieldsLength, order)
            val content = read(bodyLength)
            // Skips signals, and a late reply to a call that timed out.
            if (fields[REPLY_SERIAL] != serial) continue
            if (header[1].toInt() != METHOD_RETURN) throw IOException("D-Bus: $iface.$member failed")
            return Reply(content, fields[SIGNATURE] as String?, order)
        }
    }

    private fun authenticate() {
        deadline = System.nanoTime() + TIMEOUT_MS * 1_000_000
        // The bus wants the user id as the hex of its decimal digits.
        val uid = File("/proc/self/status").readText().substringAfter("\nUid:\t").takeWhile { it in '0'..'9' }
        write("\u0000AUTH EXTERNAL ${HexFormat.of().formatHex(uid.toByteArray())}\r\n".toByteArray())
        val line = StringBuilder()
        while (!line.endsWith("\n")) line.append(read(1)[0].toInt().toChar())
        if (!line.startsWith("OK ")) throw IOException("D-Bus: login refused")
        write("BEGIN\r\n".toByteArray())
        call("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "Hello")
    }

    private fun write(bytes: ByteArray) {
        val buffer = ByteBuffer.wrap(bytes)
        while (buffer.hasRemaining()) {
            if (channel.write(buffer) == 0) await(SelectionKey.OP_WRITE)
        }
    }

    private fun read(length: Int): ByteArray {
        val buffer = ByteBuffer.allocate(length)
        while (buffer.hasRemaining()) {
            val n = channel.read(buffer)
            if (n < 0) throw IOException("D-Bus: closed")
            if (n == 0) await(SelectionKey.OP_READ)
        }
        return buffer.array()
    }

    /** Waits until the socket is ready for [operation], or throws at the call's deadline. */
    private fun await(operation: Int) {
        val left = (deadline - System.nanoTime()) / 1_000_000
        if (left <= 0) throw IOException("D-Bus: no reply")
        key.interestOps(operation)
        selector.select(left)
        selector.selectedKeys().clear()
    }

    class Reply(private val body: ByteArray, private val signature: String?, order: ByteOrder) {
        private val buffer = ByteBuffer.wrap(body).order(order)

        /** The reply's only value, a UINT32, also inside variants. */
        fun uint(): Int {
            var type = signature
            var at = 0
            // A variant is its value's signature (a length byte, the text, a zero) and then the value.
            while (type == "v") {
                val length = body[at].toInt()
                type = String(body, at + 1, length)
                at += length + 2
            }
            if (type != "u") throw IOException("D-Bus: expected a number, got $type")
            return buffer.getInt(at + padding(at, 4))
        }

        /** The reply's only value, an object path. */
        fun path(): String {
            if (signature != "o") throw IOException("D-Bus: expected a path, got $signature")
            return String(body, 4, buffer.getInt(0))
        }
    }

    class Writer {
        private val out = ByteArrayOutputStream(128)
        fun align(n: Int) = repeat(padding(out.size(), n)) { out.write(0) }
        fun byte(v: Int) = out.write(v)
        fun bytes(b: ByteArray) = out.writeBytes(b)
        fun uint(v: Int) {
            align(4)
            for (shift in 0..24 step 8) out.write(v ushr shift)
        }
        fun string(s: String) {
            val bytes = s.toByteArray(StandardCharsets.UTF_8)
            uint(bytes.size)
            out.writeBytes(bytes)
            out.write(0)
        }
        fun signature(s: String) {
            out.write(s.length)
            out.writeBytes(s.toByteArray())
            out.write(0)
        }
        /** An a{sv} with one string in it. */
        fun options(key: String, value: String) {
            val entry = Writer().apply { string(key); signature("s"); string(value) }.toByteArray()
            uint(entry.size)
            align(8)
            out.writeBytes(entry)
        }
        fun toByteArray(): ByteArray = out.toByteArray()
    }

    companion object {
        private const val TIMEOUT_MS = 20_000L
        private const val MAX_LENGTH = 65_536
        private const val METHOD_CALL = 1
        private const val METHOD_RETURN = 2
        private const val REPLY_SERIAL = 5
        private const val SIGNATURE = 8

        fun session(): DBus {
            val address = UnixDomainSocketAddress.of(socketPath() ?: throw IOException("D-Bus: no session bus"))
            val channel = SocketChannel.open(StandardProtocolFamily.UNIX)
            val bus = try {
                channel.connect(address)
                channel.configureBlocking(false)
                DBus(channel)
            } catch (e: Throwable) {
                channel.close()
                throw e
            }
            try {
                bus.authenticate()
            } catch (e: Throwable) {
                bus.close()
                throw e
            }
            return bus
        }

        private fun padding(size: Int, n: Int) = -size and (n - 1)

        private fun socketPath(): String? {
            val address = System.getenv("DBUS_SESSION_BUS_ADDRESS").orEmpty()
            for (entry in address.split(';')) {
                if (!entry.startsWith("unix:")) continue
                for (option in entry.substring(5).split(',')) {
                    if (option.startsWith("path=")) return unescape(option.substring(5))
                }
            }
            val runtime = System.getenv("XDG_RUNTIME_DIR")
            if (runtime.isNullOrEmpty()) return null
            return File(runtime, "bus").takeIf { it.exists() }?.path
        }

        /** Undoes the %XX escapes of a bus address. */
        private fun unescape(s: String) = if ('%' in s) java.net.URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8) else s

        private fun message(serial: Int, path: String, iface: String, member: String, dest: String, signature: String?, body: ByteArray): ByteArray {
            val fields = Writer().apply {
                fun field(code: Int, type: String, value: String) {
                    align(8)
                    byte(code)
                    signature(type)
                    if (type == "g") signature(value) else string(value)
                }
                field(1, "o", path)
                field(2, "s", iface)
                field(3, "s", member)
                field(6, "s", dest)
                if (signature != null) field(SIGNATURE, "g", signature)
            }.toByteArray()
            return Writer().apply {
                byte('l'.code) // little endian
                byte(METHOD_CALL)
                byte(0) // flags
                byte(1) // protocol version
                uint(body.size)
                uint(serial)
                uint(fields.size)
                bytes(fields)
                align(8)
                bytes(body)
            }.toByteArray()
        }

        /** A message's header fields by their code, the numbers and texts among them. */
        private fun headerFields(fields: ByteArray, length: Int, order: ByteOrder): Map<Int, Any> {
            val buffer = ByteBuffer.wrap(fields).order(order)
            val found = HashMap<Int, Any>()
            var at = 0
            while (at < length) {
                at += padding(at, 8)
                val code = fields[at].toInt()
                val type = fields[at + 2].toInt().toChar() // Header fields have one-letter types.
                at += 4
                when (type) {
                    'u' -> {
                        found[code] = buffer.getInt(at)
                        at += 4
                    }
                    'g' -> {
                        val size = fields[at].toInt()
                        found[code] = String(fields, at + 1, size)
                        at += size + 2
                    }
                    else -> {
                        val size = buffer.getInt(at)
                        found[code] = String(fields, at + 4, size)
                        at += size + 5
                    }
                }
            }
            return found
        }
    }
}
