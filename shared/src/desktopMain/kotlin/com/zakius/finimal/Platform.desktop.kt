package com.zakius.finimal

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.platform.Font
import finimal.core.catching
import org.jetbrains.skiko.SystemTheme
import org.jetbrains.skiko.currentSystemTheme
import finimal.core.writeAtomically
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

// Skiko reads the Linux theme through dlopen("libdbus-1.so"), a name only the D-Bus development package installs. Without
// it, Skiko reports UNKNOWN and isSystemInDarkTheme() says light, while the fast-start panels paint dark. window.dark is
// the app's own reading of the same portal setting (LinuxEnv.querySystemDarkTheme), so it decides when Skiko can't.
@Composable
internal actual fun platformColors(dark: Boolean): ColorScheme {
    val useDark = if (currentSystemTheme == SystemTheme.UNKNOWN) App.platform.store["window.dark"] as Boolean? ?: dark else dark
    return if (useDark) darkColorScheme() else lightColorScheme()
}

private val desktopIconFontFamily: FontFamily by lazy {
    val bytes = Thread.currentThread().contextClassLoader.getResourceAsStream("finimal_icons.ttf")!!.use { it.readAllBytes() }
    FontFamily(Font("finimal_icons.ttf", bytes))
}
internal actual fun iconFontFamily(): FontFamily = desktopIconFontFamily

@Composable
internal actual fun smallestWidthDp(): Int {
    val size = LocalWindowInfo.current.containerSize
    val density = LocalDensity.current
    val smallestPx = minOf(size.width, size.height)
    return with(density) { smallestPx.toDp().value.toInt() }
}

object Toasts {
    var current by mutableStateOf<Pair<Int, String>?>(null)
        private set
    private var seq = 0
    fun show(text: String) {
        seq++
        current = Pair(seq, text)
    }
}

actual fun toast(text: String) = Toasts.show(text)

/** The desktop has no network-change events to listen to, so the user presses the on-screen Retry instead. */
@Composable
internal actual fun RetryOnNewNetwork(onRetry: () -> Unit) {}

/**
 * [KeyValueStore] in one JSON file. Uses a tiny hand-written flat JSON reader/writer so cold start never loads
 * `kotlinx.serialization`. Reads and updates happen in memory immediately; disk writes are coalesced onto a
 * lazily-created background thread so UI clicks (sort, unplayed, audio delay, window save) never block on fsync.
 */
class JsonFileStore(private val file: File) : KeyValueStore {
    private val values: MutableMap<String, Any?> = catching {
        if (!file.exists()) LinkedHashMap() else FlatJson.parse(file.readText())
    }.getOrDefault(LinkedHashMap())

    @Volatile private var pendingJson: String? = null
    private var writer: ExecutorService? = null
    private val writing = Any()

    private fun ensureWriter(): ExecutorService {
        writer?.let { return it }
        val created = Executors.newSingleThreadExecutor { task ->
            Thread(task, "prefs-writer").apply { isDaemon = true }
        }
        writer = created
        Runtime.getRuntime().addShutdownHook(Thread { flush() })
        return created
    }

    @Synchronized override fun get(key: String): Any? = values[key]
    @Synchronized override fun keys(): Set<String> = values.keys.toSet()

    @Synchronized
    override fun edit(block: MutableMap<String, Any?>.() -> Unit) {
        val changes = LinkedHashMap<String, Any?>().apply(block)
        var changed = false
        for ((k, v) in changes) {
            if (v == null) {
                if (values.containsKey(k)) {
                    values.remove(k)
                    changed = true
                }
            } else {
                val normalized: Any = when (v) {
                    is String, is Boolean -> v
                    is Number -> v.toLong()
                    else -> error("unsupported $v")
                }
                if (values[k] != normalized) {
                    values[k] = normalized
                    changed = true
                }
            }
        }
        if (!changed) return
        val encoded = FlatJson.stringify(values)
        val needsSchedule = pendingJson == null
        pendingJson = encoded
        if (needsSchedule) {
            ensureWriter().execute { flush() }
        }
    }

    /**
     * Returns once every edit so far was written, or its write failed. The writer thread and the shutdown hook can both be here, and two writes
     * at once would share one temporary file, so one waits for the other.
     */
    fun flush() = synchronized(writing) {
        while (true) {
            val toWrite = synchronized(this) {
                val p = pendingJson ?: return
                pendingJson = null
                p
            }
            catching {
                file.parentFile?.mkdirs()
                file.writeAtomically(toWrite)
            }
        }
    }
}

private object FlatJson {
    fun stringify(map: Map<String, Any?>): String {
        val sb = StringBuilder(map.size * 32 + 2)
        sb.append('{')
        var first = true
        for ((k, v) in map) {
            if (v == null) continue
            if (!first) sb.append(',')
            first = false
            appendString(sb, k)
            sb.append(':')
            when (v) {
                is String -> appendString(sb, v)
                is Boolean -> sb.append(if (v) "true" else "false")
                is Number -> sb.append(v.toLong())
                else -> error("unsupported $v")
            }
        }
        sb.append('}')
        return sb.toString()
    }

    private fun appendString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (i in 0 until s.length) {
            when (val c = s[i]) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c.code < 0x20) {
                    sb.append("\\u00")
                    val hex = "0123456789abcdef"
                    sb.append(hex[(c.code ushr 4) and 0xF])
                    sb.append(hex[c.code and 0xF])
                } else {
                    sb.append(c)
                }
            }
        }
        sb.append('"')
    }

    fun parse(text: String): MutableMap<String, Any?> {
        val p = Parser(text)
        p.skipWs()
        if (!p.consume('{')) return LinkedHashMap()
        val out = LinkedHashMap<String, Any?>()
        p.skipWs()
        if (p.consume('}')) return out
        while (true) {
            p.skipWs()
            val key = p.readString() ?: return LinkedHashMap()
            p.skipWs()
            if (!p.consume(':')) return LinkedHashMap()
            p.skipWs()
            val value = p.readValue()
            if (value != null) out[key] = value
            p.skipWs()
            if (p.consume(',')) continue
            if (p.consume('}')) return out
            return LinkedHashMap()
        }
    }

    private class Parser(private val s: String) {
        private var i = 0
        private val n = s.length

        fun skipWs() {
            while (i < n) {
                val c = s[i]
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') i++ else break
            }
        }

        fun consume(ch: Char): Boolean {
            if (i < n && s[i] == ch) {
                i++
                return true
            }
            return false
        }

        fun readString(): String? {
            if (!consume('"')) return null
            val start = i
            while (i < n) {
                val c = s[i]
                if (c == '"') return s.substring(start, i++)
                if (c == '\\') break
                i++
            }
            val sb = StringBuilder(s.substring(start, i))
            while (i < n) {
                val c = s[i++]
                if (c == '"') return sb.toString()
                if (c == '\\') {
                    if (i >= n) return null
                    when (val esc = s[i++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 4 > n) return null
                            val code = s.substring(i, i + 4).toIntOrNull(16) ?: return null
                            sb.append(code.toChar())
                            i += 4
                        }
                        else -> return null
                    }
                } else {
                    sb.append(c)
                }
            }
            return null
        }

        fun readValue(): Any? {
            if (i >= n) return null
            return when (s[i]) {
                '"' -> readString()
                't' -> if (s.startsWith("true", i)) { i += 4; true } else null
                'f' -> if (s.startsWith("false", i)) { i += 5; false } else null
                'n' -> if (s.startsWith("null", i)) { i += 4; null } else null
                '{', '[' -> { skipNested(); null }
                '-', in '0'..'9' -> readNumber()
                else -> null
            }
        }

        private fun readNumber(): Long? {
            val start = i
            if (s[i] == '-') i++
            while (i < n && s[i] in '0'..'9') i++
            var isFloat = false
            if (i < n && s[i] == '.') {
                isFloat = true
                i++
                while (i < n && s[i] in '0'..'9') i++
            }
            if (i < n && (s[i] == 'e' || s[i] == 'E')) {
                isFloat = true
                i++
                if (i < n && (s[i] == '+' || s[i] == '-')) i++
                while (i < n && s[i] in '0'..'9') i++
            }
            if (isFloat) return null
            return s.substring(start, i).toLongOrNull()
        }

        private fun skipNested() {
            var depth = 0
            while (i < n) {
                when (s[i]) {
                    '"' -> if (readString() == null) { i = n; return }
                    '{', '[' -> { depth++; i++ }
                    '}', ']' -> {
                        depth--
                        i++
                        if (depth <= 0) return
                    }
                    else -> i++
                }
            }
        }
    }
}
