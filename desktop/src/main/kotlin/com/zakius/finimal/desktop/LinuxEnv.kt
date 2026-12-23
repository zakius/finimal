package com.zakius.finimal.desktop

import finimal.core.catching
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

    private fun queryPortalColorScheme(): Int = DBus.session().use { bus ->
        bus.call("org.freedesktop.portal.Desktop", "/org/freedesktop/portal/desktop", "org.freedesktop.portal.Settings", "Read", "ss") {
            string("org.freedesktop.appearance")
            string("color-scheme")
        }.uint()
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
