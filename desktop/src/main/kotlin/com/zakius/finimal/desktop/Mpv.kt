package com.zakius.finimal.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asComposeImageBitmap
import androidx.compose.ui.unit.IntSize
import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.ptr.PointerByReference
import finimal.core.MAX_EARLY_START_MS
import finimal.core.catching
import java.lang.ref.Reference
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.skia.Bitmap
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.ImageInfo

/** The part of libmpv's client and render API ([client.h], [render.h], mpv 0.41) the player uses. */
@Suppress("FunctionName")
private interface LibMpv : Library {
    fun mpv_create(): Pointer?
    fun mpv_initialize(ctx: Pointer): Int
    fun mpv_set_option_string(ctx: Pointer, name: String, data: String): Int
    /** [args] ends with null. */
    fun mpv_command_async(ctx: Pointer, replyUserdata: Long, args: Array<String?>): Int
    fun mpv_observe_property(ctx: Pointer, replyUserdata: Long, name: String, format: Int): Int
    fun mpv_get_property_string(ctx: Pointer, name: String): Pointer?
    fun mpv_wait_event(ctx: Pointer, timeout: Double): Pointer
    fun mpv_wakeup(ctx: Pointer)
    fun mpv_terminate_destroy(ctx: Pointer)
    fun mpv_free(data: Pointer)
    fun mpv_render_context_create(res: PointerByReference, mpv: Pointer, params: Pointer): Int
    fun mpv_render_context_set_update_callback(ctx: Pointer, callback: UpdateCallback?, data: Pointer?)
    fun mpv_render_context_update(ctx: Pointer): Long
    fun mpv_render_context_render(ctx: Pointer, params: Pointer): Int
    fun mpv_render_context_free(ctx: Pointer)

    fun interface UpdateCallback : Callback { fun invoke(data: Pointer?) }
}

@Suppress("FunctionName")
private interface LibC : Library {
    fun setlocale(category: Int, locale: String): Pointer?
    fun dlopen(name: String, flags: Int): Pointer?
    fun malloc_trim(pad: Long): Int
}

private const val RTLD_LAZY = 1
private const val RTLD_NOLOAD = 4
private const val PRELOAD_KEY = "mpv.preload"
private val PRELOADS = listOf("libsmbclient.so.0", "libshaderc_shared.so.1", "libsrt.so.1.5", "libcaca.so.0")

private object Lib {
    /** Linux runtime packages ship only the versioned name (Debian's libmpv2 has libmpv.so.2), and Windows builds name the DLL libmpv-2. */
    val mpv: LibMpv by lazy {
        val os = System.getProperty("os.name")
        // Windows has no system libmpv, so the app ships one in its resources folder. A newer libmpv-2.dll in
        // %APPDATA%\finimal takes precedence, so mpv can be updated without a new finimal release.
        val appData = System.getenv("APPDATA")
        val userDir = if (os.startsWith("Windows") && appData != null) "$appData\\finimal" else null
        val dirs = listOfNotNull(userDir, System.getProperty("compose.application.resources.dir"))
        if (dirs.isNotEmpty()) System.setProperty("jna.library.path", dirs.joinToString(java.io.File.pathSeparator))
        // libmpv refuses to start unless numbers parse the C way, but the JVM sets the user's locale, which may use a
        // decimal comma. Windows libmpv has no such check.
        if (!os.startsWith("Windows")) {
            val libc = Native.load("c", LibC::class.java)
            val category = if (os.startsWith("Mac")) LC_NUMERIC_MAC else LC_NUMERIC_LINUX
            libc.setlocale(category, "C")
        }
        val names = if (os.startsWith("Windows")) {
            listOf("libmpv-2", "mpv-2", "mpv", "mpv-1")
        } else {
            listOf("libmpv.so.2", "mpv", "mpv-2", "mpv-1")
        }
        // mpv's strings are UTF-8 everywhere. JNA would use the system's charset, which on Windows is a legacy code page.
        val options = mapOf(Library.OPTION_STRING_ENCODING to "UTF-8")
        val loaded = names.firstNotNullOfOrNull { name -> catching { Native.load(name, LibMpv::class.java, options) }.getOrNull() }
        loaded ?: throw UnsatisfiedLinkError("libmpv not found (tried ${names.joinToString()}). On Linux install libmpv2.")
    }
}

private const val LC_NUMERIC_LINUX = 1
private const val LC_NUMERIC_MAC = 4
private const val FORMAT_STRING = 1
private const val FORMAT_FLAG = 3
private const val FORMAT_DOUBLE = 5
private const val EVENT_SHUTDOWN = 1
private const val EVENT_END_FILE = 7
private const val EVENT_FILE_LOADED = 8
private const val EVENT_PLAYBACK_RESTART = 21
private const val EVENT_PROPERTY_CHANGE = 22
private const val END_FILE_REASON_ERROR = 4
private const val RENDER_PARAM_API_TYPE = 1
private const val RENDER_PARAM_SW_SIZE = 17
private const val RENDER_PARAM_SW_FORMAT = 18
private const val RENDER_PARAM_SW_STRIDE = 19
private const val RENDER_PARAM_SW_POINTER = 20
private const val RENDER_UPDATE_FRAME = 1L
private const val MIN_SUBTITLED_HEIGHT = 1080
private const val SEEK_NOTICE_MS = 500L

/**
 * The size mpv renders at for a canvas. It has the canvas's shape, so mpv letterboxes the video and places subtitles in
 * the bars as if it drew the whole canvas, but it is small enough that the video isn't enlarged: mpv would do that on the
 * CPU, and the GPU does it for free. Subtitles are drawn at this size too, so while they show it keeps at least
 * [MIN_SUBTITLED_HEIGHT] lines: text enlarged from a 480p frame is blurry.
 * A [videoWidth] or [videoHeight] of 0 means the video's size isn't known yet.
 */
internal fun renderSize(canvasWidth: Int, canvasHeight: Int, videoWidth: Int, videoHeight: Int, subtitles: Boolean): IntSize {
    val canvas = IntSize(canvasWidth, canvasHeight)
    if (canvasWidth <= 0 || canvasHeight <= 0 || videoWidth <= 0 || videoHeight <= 0) return canvas
    // The side the video fills gets the video's exact size, so mpv only converts colours. The other side rounds up, so it
    // can't squeeze the video by a pixel.
    val fillsWidth = canvasWidth.toLong() * videoHeight <= canvasHeight.toLong() * videoWidth
    val size = if (fillsWidth) {
        IntSize(videoWidth, scaleUp(canvasHeight, videoWidth, canvasWidth))
    } else {
        IntSize(scaleUp(canvasWidth, videoHeight, canvasHeight), videoHeight)
    }
    val minHeight = if (subtitles) minOf(MIN_SUBTITLED_HEIGHT, canvasHeight) else 0
    return when {
        size.width >= canvasWidth || size.height >= canvasHeight -> canvas
        size.height < minHeight -> IntSize(scaleUp(canvasWidth, minHeight, canvasHeight), minHeight)
        else -> size
    }
}

/** [n] * [numerator] / [denominator], rounded up. */
private fun scaleUp(n: Int, numerator: Int, denominator: Int): Int =
    ((n.toLong() * numerator + denominator - 1) / denominator).toInt()

/**
 * One libmpv player drawing into Skia bitmaps through mpv's software renderer, so Compose draws our controls over it.
 * Nothing here blocks the UI thread. Commands run async, properties arrive as observed events, and frames render on
 * their own thread. The Android mpv build froze when it read properties on the main thread while the core was busy.
 */
class Mpv(options: Map<String, String>) {
    private val lib = Lib.mpv
    private val ctx: Pointer = lib.mpv_create() ?: error("mpv_create failed")

    var position by mutableDoubleStateOf(0.0); private set
    var duration by mutableDoubleStateOf(0.0); private set
    var cachedUntil by mutableDoubleStateOf(0.0); private set
    var paused by mutableStateOf(false); private set
    var buffering by mutableStateOf(true); private set
    var eof by mutableStateOf(false); private set
    var speed by mutableDoubleStateOf(1.0); private set
    var volume by mutableDoubleStateOf(100.0); private set
    var muted by mutableStateOf(false); private set
    var loaded by mutableStateOf(false); private set
    /** Where playback of the last [load] began, in seconds. Null until its first frame. */
    var playbackStart by mutableStateOf<Double?>(null); private set
    /** Set when a file ends with an error; cleared by the next [load]. */
    var error by mutableStateOf<String?>(null); private set
    /** Bumped when the track list changes, so menus re-read [tracks]. */
    var tracksChanged by mutableIntStateOf(0); private set
    var frame by mutableStateOf<ImageBitmap?>(null); private set
    /** What the system's ffmpeg lacks for the playing video. Known from the first frame, or the first sound without a picture. */
    var decoderGap by mutableStateOf<DecoderGap?>(null); private set

    private class Seek(val target: Double, val askedAt: Long)

    private val lastSeek = AtomicReference<Seek?>()

    /** Runs on the event thread once a file is loaded, to add external subtitles and pick tracks. */
    var onLoaded: () -> Unit = {}

    private var render: Pointer? = null
    private val renderThread: Thread
    private val eventThread: Thread
    private val handle = ReentrantReadWriteLock()
    private val renderSignal = Any()
    @Volatile private var dirty = false
    @Volatile private var closed = false
    @Volatile private var canvasW = 0
    @Volatile private var canvasH = 0
    @Volatile private var videoW = 0
    @Volatile private var videoH = 0
    @Volatile private var subtitles = false
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private fun signalRender() = (renderSignal as Object).notifyAll()

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private fun awaitRender() = (renderSignal as Object).wait()

    // Held in a field because mpv's native reference doesn't keep it alive: JNA would garbage-collect a callback nothing in the JVM references.
    private val updateCallback = LibMpv.UpdateCallback { requestRender() }

    private fun requestRender() = synchronized(renderSignal) {
        dirty = true
        signalRender()
    }

    init {
        // Config files and key bindings would only get in the way of an embedded player. Scripts are off because the
        // built-in ones do nothing useful here but cost start time. The ytdl hook would even run yt-dlp on
        // extension-less http URLs like the scratch proxy's.
        val defaults = mapOf("config" to "no", "input-default-bindings" to "no", "osc" to "no", "load-scripts" to "no", "ytdl" to "no",
            "vo" to "libmpv", "keep-open" to "yes", "hwdec" to "auto-copy", "idle" to "yes", "terminal" to "no")
        val logFile = System.getenv("FINIMAL_MPV_LOG")
        val log = if (logFile != null) mapOf("log-file" to logFile, "msg-level" to "all=v") else emptyMap()
        (defaults + options + log).forEach { (k, v) -> lib.mpv_set_option_string(ctx, k, v) }
        check(lib.mpv_initialize(ctx) >= 0) { "mpv_initialize failed" }
        listOf("time-pos" to FORMAT_DOUBLE, "duration" to FORMAT_DOUBLE, "demuxer-cache-time" to FORMAT_DOUBLE, "pause" to FORMAT_FLAG,
            "paused-for-cache" to FORMAT_FLAG, "seeking" to FORMAT_FLAG, "eof-reached" to FORMAT_FLAG, "speed" to FORMAT_DOUBLE,
            "volume" to FORMAT_DOUBLE, "mute" to FORMAT_FLAG, "track-list/count" to FORMAT_DOUBLE, "core-idle" to FORMAT_FLAG,
            "dwidth" to FORMAT_DOUBLE, "dheight" to FORMAT_DOUBLE, "current-tracks/sub/id" to FORMAT_DOUBLE,
        ).forEach { (name, format) -> lib.mpv_observe_property(ctx, 0, name, format) }
        val apiType = Memory(3).apply { setString(0, "sw") }
        val params = renderParams(listOf(RENDER_PARAM_API_TYPE to apiType))
        val ref = PointerByReference()
        check(lib.mpv_render_context_create(ref, ctx, params) >= 0) { "mpv_render_context_create failed" }
        Reference.reachabilityFence(apiType)
        render = ref.value
        lib.mpv_render_context_set_update_callback(render!!, updateCallback, null)
        eventThread = thread(name = "mpv-events", isDaemon = true) { events() }
        renderThread = thread(name = "mpv-render", isDaemon = true) { renderLoop() }
    }

    /**
     * The start position [load] was given, until playback has started at the keyframe before it. Until then no frame or
     * position is let out, because the keyframe may turn out to be too far back.
     */
    @Volatile private var keyframeStart: Double? = null
    @Volatile private var startCorrected = false

    private fun tooEarly(seconds: Double): Boolean {
        val wanted = keyframeStart ?: return false
        return seconds < wanted - MAX_EARLY_START_MS / 1000.0
    }

    @Volatile private var seekingNow = false
    private var cacheWait = false
    private var coreIdle = true

    private fun events() {
        while (true) {
            val e = lib.mpv_wait_event(ctx, -1.0)
            if (closed) return
            // Forget the target once its seek is done, or a later wait for data would bring it back.
            val asked = lastSeek.get()
            if (asked != null && !running(asked)) lastSeek.compareAndSet(asked, null)
            when (e.getInt(0)) {
                EVENT_SHUTDOWN -> return
                EVENT_FILE_LOADED -> {
                    onLoaded()
                    loaded = true
                    tracksChanged++
                }
                // A load or a seek has its first frame. Until then time-pos reads the position asked for.
                EVENT_PLAYBACK_RESTART -> if (playbackStart == null) {
                    decoderGap = decoderGap(tracks())
                    val wanted = keyframeStart
                    val landed = get("time-pos")?.toDoubleOrNull()
                    if (wanted != null && landed != null && tooEarly(landed) && !startCorrected) {
                        startCorrected = true
                        command("seek", "$wanted", "absolute+exact")
                    } else {
                        if (landed != null) position = landed
                        playbackStart = landed
                        keyframeStart = null
                        requestRender()
                    }
                }
                EVENT_END_FILE -> {
                    val d = e.getPointer(16)
                    if (d != null) {
                        loaded = false
                        if (d.getInt(0) == END_FILE_REASON_ERROR) error = "Playback failed (mpv error ${d.getInt(4)})."
                    }
                }
                EVENT_PROPERTY_CHANGE -> {
                    val p = e.getPointer(16) ?: continue
                    val name = p.getPointer(0).getString(0)
                    val data = p.getPointer(16)
                    val format = p.getInt(8)
                    val d = if (format == FORMAT_DOUBLE && data != null) data.getDouble(0) else null
                    val f = if (format == FORMAT_FLAG && data != null) data.getInt(0) != 0 else null
                    when (name) {
                        "time-pos" -> {
                            val seconds = d ?: 0.0
                            val moved = kotlin.math.abs(seconds - position) >= 0.25 || seconds == 0.0
                            if (moved && !tooEarly(seconds)) position = seconds
                        }
                        "duration" -> duration = d ?: 0.0
                        // Arrives for every packet read. A drop (a seek or a new file) shows at once.
                        "demuxer-cache-time" -> {
                            val seconds = d ?: 0.0
                            if (seconds < cachedUntil || seconds - cachedUntil >= 0.5) cachedUntil = seconds
                        }
                        "pause" -> paused = f ?: false
                        "paused-for-cache" -> cacheWait = f ?: false
                        "seeking" -> seekingNow = f ?: false
                        "core-idle" -> coreIdle = f ?: true
                        "eof-reached" -> eof = f ?: false
                        "speed" -> speed = d ?: 1.0
                        "volume" -> volume = d ?: 100.0
                        "mute" -> muted = f ?: false
                        "track-list/count" -> tracksChanged++
                        // Between files the size is unavailable. Keeping the old one avoids redrawing then, which would
                        // replace the last frame, shown while reconnecting, with black.
                        "dwidth" -> if (d != null) {
                            videoW = d.toInt()
                            requestRender()
                        }
                        "dheight" -> if (d != null) {
                            videoH = d.toInt()
                            requestRender()
                        }
                        "current-tracks/sub/id" -> {
                            subtitles = d != null
                            if (loaded) requestRender()
                        }
                    }
                }
            }
            buffering = !loaded || cacheWait || seekingNow || keyframeStart != null
        }
    }

    /** Sets the size of the video area in pixels. Frames are at most this large and have its shape; see [renderSize]. */
    fun resize(width: Int, height: Int) {
        if (width == canvasW && height == canvasH) return
        canvasW = width
        canvasH = height
        requestRender()
    }

    // The bitmaps not on screen, oldest first. One is reused only after two newer frames came out, because Compose and the
    // GPU upload may still be reading the previous one while the next is written.
    private val bitmaps = ArrayDeque<Bitmap>()

    private fun renderLoop() {
        var current: Bitmap? = null
        var heldBack = false
        val sizeMem = Memory(8)
        val formatMem = Memory(5).apply { setString(0, "bgr0") }
        val strideMem = Memory(8)
        val params = Memory(16L * 5).apply {
            clear()
            setInt(0L, RENDER_PARAM_SW_SIZE)
            setPointer(8L, sizeMem)
            setInt(16L, RENDER_PARAM_SW_FORMAT)
            setPointer(24L, formatMem)
            setInt(32L, RENDER_PARAM_SW_STRIDE)
            setPointer(40L, strideMem)
            setInt(48L, RENDER_PARAM_SW_POINTER)
        }
        while (true) {
            synchronized(renderSignal) {
                while (!dirty && !closed) awaitRender()
                dirty = false
            }
            if (closed) return
            val r = render ?: return
            val flags = lib.mpv_render_context_update(r)
            val (w, h) = renderSize(canvasW, canvasH, videoW, videoH, subtitles)
            if (w <= 0 || h <= 0) continue
            // mpv only announces new frames, so after a resize, redraw the last frame at the new size.
            val newFrame = (flags and RENDER_UPDATE_FRAME) != 0L
            if (!newFrame && current != null && current.width == w && current.height == h) {
                if (heldBack && keyframeStart == null) {
                    heldBack = false
                    frame = current.asComposeImageBitmap()
                }
                continue
            }
            val spare = if (bitmaps.size == 2) bitmaps.removeFirst() else null
            val bitmap = if (spare != null && spare.width == w && spare.height == h) {
                spare
            } else {
                frameBitmap(w, h)
            }
            // The pixels belong to the bitmap. Closing the Pixmap frees only its native wrapper, which would otherwise
            // pile up once per frame until the garbage collector runs.
            val address = bitmap.peekPixels()?.use { it.addr } ?: continue
            sizeMem.setInt(0, w)
            sizeMem.setInt(4, h)
            strideMem.setLong(0, bitmap.rowBytes.toLong())
            params.setPointer(56L, Pointer(address))
            if (closed) return
            lib.mpv_render_context_render(r, params)
            // mpv reads these during the native call, so keep the backing allocations reachable until it returns.
            Reference.reachabilityFence(sizeMem)
            Reference.reachabilityFence(formatMem)
            Reference.reachabilityFence(strideMem)
            bitmap.notifyPixelsChanged()
            if (current != null) bitmaps.addLast(current)
            current = bitmap
            // mpv waits for each frame to be rendered, so one held back is rendered too.
            heldBack = keyframeStart != null
            if (!heldBack) frame = bitmap.asComposeImageBitmap()
        }
    }

    /** Builds an mpv_render_param[] ending with a zero entry. Each { int type; void *data } entry is 16 bytes on 64-bit. */
    private fun renderParams(list: List<Pair<Int, Pointer>>): Memory {
        val m = Memory(16L * (list.size + 1)).apply { clear() }
        list.forEachIndexed { i, (type, data) ->
            m.setInt(16L * i, type)
            m.setPointer(16L * i + 8, data)
        }
        return m
    }

    fun command(vararg args: String) = handle.read {
        if (!closed) lib.mpv_command_async(ctx, 0, arrayOf(*args, null))
    }

    fun set(name: String, value: String) = command("set", name, value)

    /**
     * [atKeyframe] starts at the last keyframe before [startSeconds] instead, so no video is fetched or decoded that isn't
     * shown. mpv can't limit how far back that is, so a start more than [MAX_EARLY_START_MS] early is corrected by a seek.
     */
    fun load(url: String, startSeconds: Double, atKeyframe: Boolean = false) {
        error = null
        loaded = false
        lastSeek.set(null)
        playbackStart = null
        keyframeStart = if (atKeyframe) startSeconds else null
        startCorrected = false
        // Applies to the start only: every seek says itself whether it is exact.
        set("hr-seek", if (atKeyframe) "no" else "default")
        // Without this only an exact start looks for a subtitle that began before the keyframe and still shows.
        if (atKeyframe) set("demuxer-mkv-subtitle-preroll", "yes")
        // Set the start property rather than pass loadfile's per-file options. Their argument position moved in mpv 0.38,
        // which added an index before them, and 0.37 (Ubuntu 24.04) rejects the newer form. Commands run in order, so
        // the start is set by the time the file opens.
        set("start", "$startSeconds")
        command("loadfile", url, "replace")
    }

    /** The user's pause. mpv also pauses on its own at the end of a file (keep-open), which leaves this false. */
    var pauseWanted = false; private set
    fun play() {
        pauseWanted = false
        set("pause", "no")
    }
    fun pause() {
        pauseWanted = true
        set("pause", "yes")
    }
    fun seek(seconds: Double, exact: Boolean = true) {
        keyframeStart = null
        lastSeek.set(Seek(seconds, System.nanoTime()))
        command("seek", "$seconds", if (exact) "absolute+exact" else "absolute+keyframes")
    }

    /** mpv tells late that a seek began, and the end of the seek before it can arrive after this one was asked for. */
    private fun running(seek: Seek) = seekingNow || System.nanoTime() - seek.askedAt < SEEK_NOTICE_MS * 1_000_000

    /**
     * Where a skip counts from: the target of a seek that is still running, else [position]. During a seek [position] can
     * still be that of the seek before it, so quick skips counted from there would lose steps.
     */
    fun skipOrigin(): Double {
        val seek = lastSeek.get()
        return if (seek != null && running(seek)) seek.target else position
    }

    /**
     * For files without an index, where mpv goes to the keyframe after a position instead of the one before it, and so skips
     * video. Exact starts and seeks then look for a keyframe from 10 s earlier, which is as far apart as encoders usually
     * put them. That takes longer, so it isn't for every file.
     */
    fun searchFromEarlier() = set("hr-seek-demuxer-offset", "10")

    /** Plays the file's default audio track if the one set before [load] isn't in the file: mpv then plays no sound. */
    fun replaceMissingAudio(tracks: List<Track>) {
        if (tracks.any { it.type == "audio" && it.selected }) return
        // mpv has put aid back to "auto" by now without choosing a track, and ignores a value that is already set.
        set("aid", "no")
        set("aid", "auto")
    }

    /** Reads a property. Call it from the event thread or menus, never on the UI thread's frame path. */
    fun get(name: String): String? = handle.read {
        if (closed) return null
        val p = lib.mpv_get_property_string(ctx, name) ?: return null
        val value = p.getString(0, "UTF-8")
        lib.mpv_free(p)
        value
    }

    /** [fileIndex] is the stream's index in the file, which the server uses too. It is null for a subtitle added from a file. */
    class Track(val id: String, val type: String, val language: String?, val title: String?, val selected: Boolean, val channels: Int?,
        val fileIndex: Int?, val codec: String?, val decoder: String?, val picture: Boolean)

    /** Reads the track list. It blocks on the core, so call it off the UI thread. */
    fun tracks(): List<Track> {
        // mpv returns the whole list as JSON. Reading it field by field would wait on the core once per field.
        val json = get("track-list") ?: return emptyList()
        return Json.parseToJsonElement(json).jsonArray.map { element ->
            val track = element.jsonObject
            fun text(name: String) = track[name]?.jsonPrimitive?.content
            fun flag(name: String) = track[name]?.jsonPrimitive?.boolean ?: false
            Track(
                id = text("id").orEmpty(),
                type = text("type").orEmpty(),
                language = text("lang"),
                title = text("title"),
                selected = flag("selected"),
                channels = text("demux-channel-count")?.toIntOrNull(),
                // An added file reports index 0, its place in that file.
                fileIndex = if (flag("external")) null else text("ff-index")?.toIntOrNull(),
                codec = text("codec"),
                decoder = text("decoder"),
                picture = flag("image") || flag("albumart"),
            )
        }
    }

    /** mpv's own page of decoder, dropped frames, timings and buffer, drawn into the frames. load-scripts doesn't turn it off. */
    fun toggleStats() = command("script-binding", "stats/display-stats-toggle")

    /** Frees mpv off the calling thread, because shutting the core down waits for its threads. */
    fun close() {
        if (closed) return
        closed = true
        synchronized(renderSignal) { signalRender() }
        closer.execute {
            renderThread.join()
            lib.mpv_wakeup(ctx)
            eventThread.join()
            handle.write {
                val r = render
                if (r != null) {
                    lib.mpv_render_context_set_update_callback(r, null, null)
                    lib.mpv_render_context_free(r)
                }
                render = null
                lib.mpv_terminate_destroy(ctx)
            }
            // glibc would keep the memory the player freed, over 100 MB, for reuse. This hands it back to the system.
            if (System.getProperty("os.name").startsWith("Linux")) Native.load("c", LibC::class.java).malloc_trim(0)
        }
    }

    companion object {
        private val closer = Executors.newSingleThreadExecutor { task -> Thread(task, "mpv-close").apply { isDaemon = true } }

        /**
         * Loads libmpv before the first playback needs it. On Linux it pulls in about 300 libraries, and each symbol one of
         * them needs is searched for through all of them in turn. The [PRELOADS] and their own libraries need the symbols
         * that take longest to find. Loaded first, they search only among themselves, which halves the work. Which of them
         * this system's libmpv uses shows only once it is loaded, so the first run of each version notes that for the next
         * ones: loading one for nothing would waste time and memory.
         */
        fun warmLibrary() {
            if (!System.getProperty("os.name").startsWith("Linux")) {
                catching { Lib.mpv }
                return
            }
            val store = DesktopPlatform.store
            val version = DesktopPlatform.versionName
            val noted = (store[PRELOAD_KEY] as String?)?.split(' ')
            catching {
                val libc = Native.load("c", LibC::class.java)
                if (noted?.first() == version) {
                    noted.drop(1).forEach { libc.dlopen(it, RTLD_LAZY) }
                    Lib.mpv
                } else {
                    Lib.mpv
                    val used = PRELOADS.filter { libc.dlopen(it, RTLD_LAZY or RTLD_NOLOAD) != null }
                    store.edit { put(PRELOAD_KEY, (listOf(version) + used).joinToString(" ")) }
                }
            }
        }
    }
}

/** Distributions that avoid patented formats, such as Fedora, ship an ffmpeg without the H.264 and HEVC decoders. */
sealed interface DecoderGap {
    /** H.264 goes through OpenH264, which decodes on one CPU core and never on the GPU. */
    data object SlowH264 : DecoderGap
    /** mpv turns a video track off when nothing decodes it, and plays the sound alone. */
    data class NoPicture(val codec: String) : DecoderGap
}

internal fun decoderGap(tracks: List<Mpv.Track>): DecoderGap? {
    val videos = tracks.filter { it.type == "video" && !it.picture }
    val playing = videos.firstOrNull { it.selected }
    if (playing != null) return if (playing.decoder == "libopenh264") DecoderGap.SlowH264 else null
    val codec = videos.firstOrNull()?.codec ?: return null
    return DecoderGap.NoPicture(codec.uppercase())
}

private fun roundUp(n: Int, multiple: Int) = (n + multiple - 1) / multiple * multiple

/**
 * Compose makes a Skia image of a bitmap each time it draws it, and Skia copies the pixels of a mutable one for that: 33 MB
 * and 25 ms of the UI thread for a 4K frame. It shares those of an immutable bitmap. The render loop still writes new
 * frames into it, which works as long as notifyPixelsChanged() follows, since that gives the pixels a new id, and no frame
 * still on screen is overwritten.
 */
internal fun frameBitmap(width: Int, height: Int) = Bitmap().apply {
    allocPixels(ImageInfo(width, height, ColorType.BGRA_8888, ColorAlphaType.OPAQUE), roundUp(width * 4, 64))
    setImmutable()
}
