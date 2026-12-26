package com.zakius.finimal

import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import finimal.core.PendingStore
import finimal.core.catching
import finimal.core.moveOver
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import org.jellyfin.sdk.JellyfinOptions
import org.jellyfin.sdk.model.api.BaseItemDto

interface Platform {
    val versionName: String
    /** Shows the Android-only settings: interface mode, touch gestures, metered networks, decoder limits. */
    val android: Boolean
    /** Durable app files, such as download records and unsynced play state. */
    val appFiles: File
    /** Files that can be fetched again, such as saved lists. */
    val appCache: File
    val store: KeyValueStore
    /** A remote-first device (Android TV, a box without a touchscreen). */
    val autoTv: Boolean
    /** For work that outlives a screen, such as report flushes and prefetches. */
    val scope: CoroutineScope
    /** The video height a transcode asks for when Settings doesn't cap it, chosen to fit the device's H.264 decoder. */
    val transcodeHeight: Int
    /** The width in pixels posters are asked for. The grid draws them 110 to 180 dp wide. */
    val posterWidth: Int get() = 400
    /** Null where there are no downloads yet. */
    val downloads: Downloads?
    fun configure(options: JellyfinOptions.Builder)
    /** Called once right before [App.http] is constructed (e.g. OkHttp Android context registration). */
    fun beforeHttp() {}
    /** Pushes progress and applies "keep next N" in the background. */
    fun scheduleHousekeeping()
    /** Asks for the notification permission downloads show progress with, where there is one. */
    fun askNotifications()
    /** "h264 1080p60, hevc 4K…" for Settings; null hides the line. */
    fun decoderSummary(): String?
    @androidx.compose.runtime.Composable fun LastCrash() {}
    fun setAudioDelay(ms: Int)
    fun bufferBytes(): Long
    fun evictBuffer()
    /** Deletes all unpinned, non-playing entries from the playback buffer. */
    fun clearBuffer()
    /** True when the active network is metered (cellular, etc.); speculative network prefetches back off. */
    val isMetered: Boolean get() = false
    /** The network requests go out on, to compare with a later one. Null when offline, and where it isn't known. */
    val network: Any? get() = null
    /** Pre-warms a Coil image request at original size. With [diskOnly], only decodes already-cached disk entries. */
    suspend fun prefetchImage(url: String, diskOnly: Boolean) {}
    /** [prefetchImage] for each of [urls], in the background. */
    fun prefetchImages(urls: List<String>, diskOnly: Boolean) {
        // Not Coil's enqueue(), which starts every request on the UI thread.
        for (url in urls) scope.launch(Dispatchers.Default) { prefetchImage(url, diskOnly) }
    }
    suspend fun prefetchSubtitles(item: BaseItemDto) {}
}

/** Settings storage: SharedPreferences on Android, a JSON file on the desktop. Numbers come back as any [Number]. */
interface KeyValueStore {
    operator fun get(key: String): Any?
    fun keys(): Set<String>
    /** Applies all puts in [block] together. A null value removes the key. */
    fun edit(block: MutableMap<String, Any?>.() -> Unit)
}

object App {
    lateinit var platform: Platform

    val prefs by lazy { Prefs(platform.store) }
    val server by lazy { Server() }
    val http by lazy {
        platform.beforeHttp()
        val pool = ConnectionPool(16, IDLE_CONNECTION_MS, TimeUnit.MILLISECONDS)
        OkHttpClient.Builder()
            .connectionPool(pool)
            .eventListener(ForgottenConnections(pool))
            .dispatcher(Dispatcher().apply {
                maxRequests = 64
                maxRequestsPerHost = 12
            })
            .build()
    }
    val downloads get() = platform.downloads
    /** The remote-first interface: no touch-only controls, D-pad keys in the player, TV-safe margins. */
    val tv get() = when (prefs.interfaceMode) {
        1 -> false
        2 -> true
        else -> platform.autoTv
    }
    val autoTv get() = platform.autoTv

    @Volatile private var _localChanges = 0
    @Volatile private var _localChangesState: MutableIntState? = null
    /** Non-composable snapshot of local play-state changes; avoids initializing [server] or Compose snapshot state. */
    val localChangesCount: Int get() = _localChanges
    /** Composable-observable counter bumped on every local play-state change; [localState] reads it so rows redraw. */
    var localChanges: Int
        get() {
            val s = _localChangesState ?: mutableIntStateOf(_localChanges).also { _localChangesState = it }
            return s.intValue
        }
        internal set(value) {
            _localChanges = value
            _localChangesState?.intValue = value
        }
    fun bumpLocalChanges() {
        val next = _localChanges + 1
        _localChanges = next
        _localChangesState?.intValue = next
    }

    @Volatile private var _sessionExpired = false
    @Volatile private var _sessionExpiredState: MutableState<Boolean>? = null
    var sessionExpired: Boolean
        get() {
            val s = _sessionExpiredState ?: mutableStateOf(_sessionExpired).also { _sessionExpiredState = it }
            return s.value
        }
        set(value) {
            _sessionExpired = value
            _sessionExpiredState?.value = value
        }

    @Volatile private var _expiredUserName: String? = null
    @Volatile private var _expiredUserNameState: MutableState<String?>? = null
    var expiredUserName: String?
        get() {
            val s = _expiredUserNameState ?: mutableStateOf(_expiredUserName).also { _expiredUserNameState = it }
            return s.value
        }
        set(value) {
            _expiredUserName = value
            _expiredUserNameState?.value = value
        }

    /**
     * Unsynced play states of the logged-in account. Each server and user has its own file, so
     * progress kept over a logout waits for that account and never reaches another.
     */
    val pending: PendingStore get() = synchronized(this) {
        if (prefs.userId == null) {
            val kept = pendingStore
            if (kept != null) return kept
        }
        val baseUrl = prefs.baseUrl
        val userId = prefs.userId
        val current = pendingStore
        if (current != null && pendingBaseUrl == baseUrl && pendingUserId == userId) return current
        val hash = java.security.MessageDigest.getInstance("SHA-1").digest("$baseUrl\u0000$userId".toByteArray())
        val name = hexPrefix(hash, 8)
        val file = File(platform.appFiles, "pending-$name.json")
        val legacy = File(platform.appFiles, "pending.json")
        if (userId != null && legacy.exists() && !file.exists()) catching { legacy.moveOver(file) }
        val store = PendingStore(file)
        pendingStore = store
        pendingBaseUrl = baseUrl
        pendingUserId = userId
        store
    }

    /** Lock-free check: true when the current account's pending store is loaded in memory and empty. */
    fun pendingLoadedEmpty(): Boolean {
        val uid = prefs.userId
        if (uid != null && (pendingUserId != uid || pendingBaseUrl != prefs.baseUrl)) return false
        // Read last: [pending] sets the store before its account, so a matching account means this is its store.
        return pendingStore?.isEmpty() == true
    }

    @Volatile private var pendingStore: PendingStore? = null
    // Two fields, not a Pair: pendingLoadedEmpty runs for every row drawn and must not allocate.
    @Volatile private var pendingBaseUrl: String? = null
    @Volatile private var pendingUserId: String? = null

    /**
     * IO one task at a time, in the order submitted. Play-state records and [Server.flush]'s read
     * share it, so a stop recorded on leaving the player lands before the next list flushes.
     */
    val disk by lazy { Dispatchers.IO.limitedParallelism(1) }

    /**
     * Buffer start and stop, one at a time in order. Kept separate from [disk] so that cache and download
     * locks never hold up play-state records.
     */
    val buffers by lazy { Dispatchers.IO.limitedParallelism(1) }

    fun sha1Hex(text: String, byteCount: Int = 20): String {
        val data = text.toByteArray(Charsets.UTF_8)
        val bitLen = data.size.toLong() * 8L
        val padLen = ((56 - (data.size + 1) % 64) + 64) % 64
        val msg = ByteArray(data.size + 1 + padLen + 8)
        data.copyInto(msg)
        msg[data.size] = 0x80.toByte()
        for (i in 0 until 8) msg[msg.size - 1 - i] = (bitLen ushr (i * 8)).toByte()
        var h0 = 0x67452301
        var h1 = 0xEFCDAB89.toInt()
        var h2 = 0x98BADCFE.toInt()
        var h3 = 0x10325476
        var h4 = 0xC3D2E1F0.toInt()
        val w = IntArray(80)
        var off = 0
        while (off < msg.size) {
            for (i in 0 until 16) {
                val j = off + i * 4
                w[i] = ((msg[j].toInt() and 0xFF) shl 24) or
                    ((msg[j + 1].toInt() and 0xFF) shl 16) or
                    ((msg[j + 2].toInt() and 0xFF) shl 8) or
                    (msg[j + 3].toInt() and 0xFF)
            }
            for (i in 16 until 80) {
                w[i] = Integer.rotateLeft(w[i - 3] xor w[i - 8] xor w[i - 14] xor w[i - 16], 1)
            }
            var a = h0; var b = h1; var c = h2; var d = h3; var e = h4
            for (i in 0 until 80) {
                val f: Int
                val k: Int
                when {
                    i < 20 -> { f = (b and c) or (b.inv() and d); k = 0x5A827999 }
                    i < 40 -> { f = b xor c xor d; k = 0x6ED9EBA1 }
                    i < 60 -> { f = (b and c) or (b and d) or (c and d); k = 0x8F1BBCDC.toInt() }
                    else -> { f = b xor c xor d; k = 0xCA62C1D6.toInt() }
                }
                val temp = Integer.rotateLeft(a, 5) + f + e + k + w[i]
                e = d; d = c; c = Integer.rotateLeft(b, 30); b = a; a = temp
            }
            h0 += a; h1 += b; h2 += c; h3 += d; h4 += e
            off += 64
        }
        val out = ByteArray(20)
        val hs = intArrayOf(h0, h1, h2, h3, h4)
        for (i in 0 until 5) {
            val v = hs[i]
            out[i * 4] = (v ushr 24).toByte()
            out[i * 4 + 1] = (v ushr 16).toByte()
            out[i * 4 + 2] = (v ushr 8).toByte()
            out[i * 4 + 3] = v.toByte()
        }
        return hexPrefix(out, byteCount)
    }

    internal fun hexPrefix(bytes: ByteArray, count: Int = bytes.size): String {
        val chars = CharArray(count * 2)
        for (i in 0 until count) {
            val v = bytes[i].toInt() and 0xFF
            chars[i * 2] = HEX[v ushr 4]
            chars[i * 2 + 1] = HEX[v and 0x0F]
        }
        return String(chars)
    }

    private const val HEX = "0123456789abcdef"
}
