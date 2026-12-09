package com.zakius.finimal.desktop

import finimal.core.catching
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SocketChannel
import java.nio.charset.StandardCharsets

/**
 * Pure-Java Linux environment queries over Unix domain sockets (X11 and D-Bus), avoiding JNA (`libjnidispatch.so`
 * extraction + `libX11.so.6` reflection) and `libdbus-1.so` on the cold-start critical path.
 */
internal object LinuxEnv {
    private const val XA_RESOURCE_MANAGER = 23
    private const val XA_STRING = 31

    /**
     * Reads `Xft.dpi` directly from the X11 root window's `RESOURCE_MANAGER` property over `/tmp/.X11-unix/X<N>`
     * and returns the rounded integer scale factor (or null if unset/unavailable).
     */
    fun queryXftScale(): Int? {
        if (!System.getProperty("os.name").startsWith("Linux")) return null
        val resources = catching { readX11ResourceManager() }.getOrNull() ?: return null
        val dpi = parseXftDpi(resources) ?: return null
        return maxOf(1, Math.round(dpi / 96.0).toInt())
    }

    /**
     * Sets `sun.java2d.uiScale` from `Xft.dpi` unless `sun.java2d.uiScale` or `J2D_UISCALE` is already set.
     */
    fun scaleFromXftDpi(): Int? {
        if (!System.getProperty("os.name").startsWith("Linux") ||
            System.getProperty("sun.java2d.uiScale") != null ||
            System.getenv("J2D_UISCALE") != null
        ) return null
        val scale = queryXftScale() ?: return null
        System.setProperty("sun.java2d.uiScale", scale.toString())
        return scale
    }

    /**
     * Queries `org.freedesktop.portal.Settings.Read("org.freedesktop.appearance", "color-scheme")` directly over
     * the D-Bus session Unix socket (1 = prefer dark, else light), matching Skiko's `isSystemInDarkTheme()`.
     * Returns null when the portal is unreachable.
     */
    fun querySystemDarkTheme(): Boolean? {
        if (!System.getProperty("os.name").startsWith("Linux")) return null
        val scheme = catching { queryPortalColorScheme() }.getOrNull() ?: return null
        return scheme == 1
    }

    internal fun parseXftDpi(resources: String): Double? {
        var lineStart = 0
        val len = resources.length
        while (lineStart < len) {
            var lineEnd = resources.indexOf('\n', lineStart)
            if (lineEnd < 0) lineEnd = len
            if (resources.regionMatches(lineStart, "Xft.dpi:", 0, 8)) {
                val raw = resources.substring(lineStart + 8, lineEnd).trim()
                val parsed = raw.toDoubleOrNull()
                if (parsed != null && parsed > 0.0) return parsed
            }
            lineStart = lineEnd + 1
        }
        return null
    }

    private fun readX11ResourceManager(): String? {
        val display = System.getenv("DISPLAY") ?: return null
        val colon = display.lastIndexOf(':')
        if (colon < 0) return null
        val host = display.substring(0, colon)
        if (host.isNotEmpty() && host != "unix") return null
        val rest = display.substring(colon + 1)
        val dot = rest.indexOf('.')
        val displayNum = if (dot >= 0) rest.substring(0, dot) else rest
        val screenNum = if (dot >= 0) rest.substring(dot + 1).toIntOrNull() ?: 0 else 0
        if (displayNum.isEmpty() || !displayNum.all { it in '0'..'9' }) return null

        val socketPath = "/tmp/.X11-unix/X$displayNum"
        if (!File(socketPath).exists()) return null

        val auth = readXAuthority(displayNum)
        val authName = auth?.first ?: ByteArray(0)
        val authData = auth?.second ?: ByteArray(0)

        SocketChannel.open(StandardProtocolFamily.UNIX).use { ch ->
            ch.connect(UnixDomainSocketAddress.of(socketPath))
            val namePad = pad4(authName.size)
            val dataPad = pad4(authData.size)
            val req = ByteBuffer.allocate(12 + authName.size + namePad + authData.size + dataPad)
                .order(ByteOrder.LITTLE_ENDIAN)
            req.put('l'.code.toByte())
            req.put(0)
            req.putShort(11)
            req.putShort(0)
            req.putShort(authName.size.toShort())
            req.putShort(authData.size.toShort())
            req.putShort(0)
            req.put(authName)
            repeat(namePad) { req.put(0) }
            req.put(authData)
            repeat(dataPad) { req.put(0) }
            req.flip()
            writeFully(ch, req)

            val hdr = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            if (!readFully(ch, hdr)) return null
            if (hdr.get(0).toInt() != 1) return null
            val extraWords = hdr.getShort(6).toInt() and 0xFFFF
            val body = ByteBuffer.allocate(extraWords * 4).order(ByteOrder.LITTLE_ENDIAN)
            if (!readFully(ch, body)) return null

            val vendorLen = body.getShort(16).toInt() and 0xFFFF
            val numScreens = body.get(20).toInt() and 0xFF
            val numFormats = body.get(21).toInt() and 0xFF
            if (numScreens == 0) return null
            var pos = 32 + vendorLen + pad4(vendorLen) + numFormats * 8
            val targetScreen = screenNum.coerceIn(0, numScreens - 1)
            for (s in 0 until targetScreen) {
                val allowedDepths = body.get(pos + 39).toInt() and 0xFF
                pos += 40
                repeat(allowedDepths) {
                    val visuals = body.getShort(pos + 2).toInt() and 0xFFFF
                    pos += 8 + visuals * 24
                }
            }
            if (pos + 4 > body.limit()) return null
            val rootWindow = body.getInt(pos)

            val getProp = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            getProp.put(20.toByte())
            getProp.put(0)
            getProp.putShort(6)
            getProp.putInt(rootWindow)
            getProp.putInt(XA_RESOURCE_MANAGER)
            getProp.putInt(XA_STRING)
            getProp.putInt(0)
            getProp.putInt(16384)
            getProp.flip()
            writeFully(ch, getProp)

            val replyHdr = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
            if (!readFully(ch, replyHdr)) return null
            if (replyHdr.get(0).toInt() != 1) return null
            val format = replyHdr.get(1).toInt() and 0xFF
            val replyWords = replyHdr.getInt(4)
            val propType = replyHdr.getInt(8)
            val valueLen = replyHdr.getInt(16)
            if (format != 8 || propType != XA_STRING || valueLen <= 0 || replyWords <= 0 || replyWords > 65536) return null
            val propBuf = ByteBuffer.allocate(replyWords * 4)
            if (!readFully(ch, propBuf)) return null
            val actualLen = minOf(valueLen, propBuf.limit())
            return String(propBuf.array(), 0, actualLen, StandardCharsets.ISO_8859_1)
        }
    }

    private fun readXAuthority(displayNum: String): Pair<ByteArray, ByteArray>? {
        val path = System.getenv("XAUTHORITY")?.takeIf { it.isNotEmpty() }
            ?: (System.getProperty("user.home")?.let { "$it/.Xauthority" } ?: return null)
        val file = File(path)
        if (!file.isFile) return null
        val bytes = catching { file.readBytes() }.getOrNull() ?: return null
        val hostname = catching { File("/proc/sys/kernel/hostname").readText().trim() }.getOrNull()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        var fallback: Pair<ByteArray, ByteArray>? = null
        while (buf.remaining() >= 2) {
            val family = buf.short.toInt() and 0xFFFF
            val addr = readU16Bytes(buf) ?: break
            val num = readU16Bytes(buf) ?: break
            val name = readU16Bytes(buf) ?: break
            val data = readU16Bytes(buf) ?: break
            val numStr = String(num, StandardCharsets.ISO_8859_1)
            if (numStr.isNotEmpty() && numStr != displayNum) continue
            val nameStr = String(name, StandardCharsets.ISO_8859_1)
            if (nameStr != "MIT-MAGIC-COOKIE-1") continue
            if (family == 256) {
                val addrStr = String(addr, StandardCharsets.ISO_8859_1)
                if (hostname != null && addrStr == hostname) return name to data
                if (fallback == null) fallback = name to data
            } else if (family == 65535) {
                if (fallback == null) fallback = name to data
            }
        }
        return fallback
    }

    private fun readU16Bytes(buf: ByteBuffer): ByteArray? {
        if (buf.remaining() < 2) return null
        val len = buf.short.toInt() and 0xFFFF
        if (buf.remaining() < len) return null
        val out = ByteArray(len)
        buf.get(out)
        return out
    }

    private fun dbusSocketPath(): String? {
        val addr = System.getenv("DBUS_SESSION_BUS_ADDRESS")
        if (!addr.isNullOrEmpty()) {
            for (entry in addr.split(';')) {
                if (!entry.startsWith("unix:")) continue
                for (kv in entry.substring(5).split(',')) {
                    if (kv.startsWith("path=")) return unescapeDbus(kv.substring(5))
                }
            }
        }
        val runtime = System.getenv("XDG_RUNTIME_DIR")
        if (!runtime.isNullOrEmpty()) {
            val f = File(runtime, "bus")
            if (f.exists()) return f.path
        }
        return null
    }

    private fun unescapeDbus(s: String): String {
        if ('%' !in s) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            if (s[i] == '%' && i + 2 < s.length) {
                val v = s.substring(i + 1, i + 3).toIntOrNull(16)
                if (v != null) {
                    sb.append(v.toChar())
                    i += 3
                    continue
                }
            }
            sb.append(s[i++])
        }
        return sb.toString()
    }

    private fun readSelfUid(): String? {
        val text = catching { File("/proc/self/status").readText() }.getOrNull() ?: return null
        val marker = "\nUid:\t"
        val idx = text.indexOf(marker)
        if (idx < 0) return null
        val start = idx + marker.length
        var end = start
        while (end < text.length && text[end] in '0'..'9') end++
        return if (end > start) text.substring(start, end) else null
    }

    private fun queryPortalColorScheme(): Int? {
        val sockPath = dbusSocketPath() ?: return null
        if (!File(sockPath).exists()) return null
        val uid = readSelfUid() ?: return null
        val uidHex = buildString(uid.length * 2) {
            for (c in uid) {
                val v = c.code
                append("0123456789abcdef"[(v ushr 4) and 0xF])
                append("0123456789abcdef"[v and 0xF])
            }
        }

        SocketChannel.open(StandardProtocolFamily.UNIX).use { ch ->
            ch.connect(UnixDomainSocketAddress.of(sockPath))
            // SASL EXTERNAL authentication
            val authCmd = "\u0000AUTH EXTERNAL $uidHex\r\n".toByteArray(StandardCharsets.US_ASCII)
            writeFully(ch, ByteBuffer.wrap(authCmd))
            val authResp = readAsciiLine(ch) ?: return null
            if (!authResp.startsWith("OK ")) return null
            writeFully(ch, ByteBuffer.wrap("BEGIN\r\n".toByteArray(StandardCharsets.US_ASCII)))

            // Pipeline Hello (serial=1) and Settings.Read (serial=2)
            val hello = buildDbusCall(
                serial = 1,
                path = "/org/freedesktop/DBus",
                iface = "org.freedesktop.DBus",
                member = "Hello",
                dest = "org.freedesktop.DBus",
                signature = null,
                body = ByteArray(0),
            )
            val bodyOut = DbusWriter().apply {
                writeString("org.freedesktop.appearance")
                writeString("color-scheme")
            }.toByteArray()
            val readCall = buildDbusCall(
                serial = 2,
                path = "/org/freedesktop/portal/desktop",
                iface = "org.freedesktop.portal.Settings",
                member = "Read",
                dest = "org.freedesktop.portal.Desktop",
                signature = "ss",
                body = bodyOut,
            )
            val combined = ByteBuffer.allocate(hello.size + readCall.size)
            combined.put(hello)
            combined.put(readCall)
            combined.flip()
            writeFully(ch, combined)

            // Read D-Bus messages until we get the reply for serial 2
            repeat(16) {
                val hdr = ByteBuffer.allocate(16)
                if (!readFully(ch, hdr)) return null
                val endian = hdr.get(0).toInt().toChar()
                val order = if (endian == 'B') ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
                hdr.order(order)
                val msgType = hdr.get(1).toInt() and 0xFF
                val bodyLen = hdr.getInt(4)
                val fieldsLen = hdr.getInt(12)
                if (fieldsLen < 0 || fieldsLen > 65536 || bodyLen < 0 || bodyLen > 65536) return null
                val fieldsPad = (8 - ((16 + fieldsLen) and 7)) and 7
                val rest = ByteBuffer.allocate(fieldsLen + fieldsPad + bodyLen).order(order)
                if (!readFully(ch, rest)) return null

                val replySerial = parseReplySerial(rest.array(), 0, fieldsLen, order)
                if (replySerial == 2) {
                    if (msgType != 2) return null // 2 = METHOD_RETURN (3 = ERROR)
                    return parseVariantUint32(rest.array(), fieldsLen + fieldsPad, bodyLen, order)
                }
            }
            return null
        }
    }

    private fun readAsciiLine(ch: SocketChannel): String? {
        val out = ByteArrayOutputStream(64)
        val one = ByteBuffer.allocate(1)
        while (out.size() < 512) {
            one.clear()
            val n = ch.read(one)
            if (n <= 0) return null
            val b = one.get(0).toInt() and 0xFF
            if (b == '\n'.code) break
            if (b != '\r'.code) out.write(b)
        }
        return out.toString(StandardCharsets.US_ASCII)
    }

    private fun buildDbusCall(
        serial: Int,
        path: String,
        iface: String,
        member: String,
        dest: String,
        signature: String?,
        body: ByteArray,
    ): ByteArray {
        val fields = DbusWriter()
        fun addField(code: Int, sig: String, value: String) {
            fields.align(8)
            fields.writeByte(code)
            fields.writeSignature(sig)
            if (sig == "g") fields.writeSignature(value) else fields.writeString(value)
        }
        addField(1, "o", path)
        addField(2, "s", iface)
        addField(3, "s", member)
        addField(6, "s", dest)
        if (signature != null) addField(8, "g", signature)
        val fieldsBytes = fields.toByteArray()
        val pad = (8 - ((16 + fieldsBytes.size) and 7)) and 7
        val buf = ByteBuffer.allocate(16 + fieldsBytes.size + pad + body.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.put('l'.code.toByte()) // little endian
        buf.put(1)                 // METHOD_CALL
        buf.put(0)                 // flags
        buf.put(1)                 // protocol version
        buf.putInt(body.size)
        buf.putInt(serial)
        buf.putInt(fieldsBytes.size)
        buf.put(fieldsBytes)
        repeat(pad) { buf.put(0) }
        buf.put(body)
        return buf.array()
    }

    private fun parseReplySerial(data: ByteArray, start: Int, len: Int, order: ByteOrder): Int? {
        val buf = ByteBuffer.wrap(data, start, len).order(order)
        var pos = 0
        while (pos < len) {
            pos = (pos + 7) and -8
            if (pos + 2 > len) break
            val code = data[start + pos].toInt() and 0xFF
            val sigLen = data[start + pos + 1].toInt() and 0xFF
            val sig = String(data, start + pos + 2, sigLen, StandardCharsets.US_ASCII)
            pos += 2 + sigLen + 1
            when (sig) {
                "u" -> {
                    pos = (pos + 3) and -4
                    val v = buf.getInt(start + pos)
                    pos += 4
                    if (code == 5) return v // REPLY_SERIAL = 5
                }
                "s", "o" -> {
                    pos = (pos + 3) and -4
                    val slen = buf.getInt(start + pos)
                    pos += 4 + slen + 1
                }
                "g" -> {
                    val glen = data[start + pos].toInt() and 0xFF
                    pos += 1 + glen + 1
                }
                else -> return null
            }
        }
        return null
    }

    /** Unwraps D-Bus `v` (or nested `v(v(u))`) returned by `org.freedesktop.portal.Settings.Read`. */
    private fun parseVariantUint32(data: ByteArray, start: Int, len: Int, order: ByteOrder): Int? {
        val buf = ByteBuffer.wrap(data).order(order)
        var pos = start
        val end = start + len
        repeat(4) {
            if (pos >= end) return null
            val sigLen = data[pos].toInt() and 0xFF
            if (pos + 1 + sigLen >= end) return null
            val sig = String(data, pos + 1, sigLen, StandardCharsets.US_ASCII)
            pos += 1 + sigLen + 1
            when (sig) {
                "u" -> {
                    val rel = pos - start
                    pos = start + ((rel + 3) and -4)
                    if (pos + 4 > end) return null
                    return buf.getInt(pos)
                }
                "v" -> { /* unwrap nested variant */ }
                else -> return null
            }
        }
        return null
    }

    private class DbusWriter {
        private val out = ByteArrayOutputStream(128)
        fun align(n: Int) {
            val rem = out.size() and (n - 1)
            if (rem != 0) repeat(n - rem) { out.write(0) }
        }
        fun writeByte(v: Int) = out.write(v)
        fun writeInt(v: Int) {
            align(4)
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }
        fun writeString(s: String) {
            val bytes = s.toByteArray(StandardCharsets.UTF_8)
            writeInt(bytes.size)
            out.write(bytes)
            out.write(0)
        }
        fun writeSignature(sig: String) {
            val bytes = sig.toByteArray(StandardCharsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes)
            out.write(0)
        }
        fun toByteArray(): ByteArray = out.toByteArray()
    }

    private fun pad4(n: Int): Int = (4 - (n and 3)) and 3

    private fun writeFully(ch: SocketChannel, buf: ByteBuffer) {
        while (buf.hasRemaining()) ch.write(buf)
    }

    private fun readFully(ch: SocketChannel, buf: ByteBuffer): Boolean {
        while (buf.hasRemaining()) {
            val n = ch.read(buf)
            if (n < 0) return false
        }
        buf.flip()
        return true
    }
}
