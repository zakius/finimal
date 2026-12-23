package com.zakius.finimal.desktop

import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.request.CachePolicy
import coil3.request.ImageRequest
import coil3.size.Size
import com.zakius.finimal.App
import com.zakius.finimal.JsonFileStore
import com.zakius.finimal.Platform
import finimal.core.catching
import java.awt.GraphicsEnvironment
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.jellyfin.sdk.JellyfinOptions
import org.jellyfin.sdk.model.DeviceInfo

private object Dirs {
    private val windows = System.getProperty("os.name").startsWith("Windows")
    private val home = System.getProperty("user.home")
    private fun env(name: String) = System.getenv(name)?.takeIf { it.isNotBlank() }
    val config = if (windows) {
        File(env("APPDATA") ?: "$home/AppData/Roaming", "finimal")
    } else {
        File(env("XDG_CONFIG_HOME") ?: "$home/.config", "finimal")
    }
    val data = if (windows) {
        File(env("LOCALAPPDATA") ?: "$home/AppData/Local", "finimal")
    } else {
        File(env("XDG_DATA_HOME") ?: "$home/.local/share", "finimal")
    }
    val cache = if (windows) File(data, "cache") else File(env("XDG_CACHE_HOME") ?: "$home/.cache", "finimal")
}

object DesktopPlatform : Platform {
    override val versionName = System.getProperty("finimal.version") ?: "dev"
    override val android = false
    override val appFiles by lazy { Dirs.data.apply { mkdirs() } }
    override val appCache by lazy { Dirs.cache.apply { mkdirs() } }
    override val store by lazy { JsonFileStore(File(Dirs.config, "settings.json")) }
    override val autoTv = false
    override val scope by lazy { CoroutineScope(SupervisorJob() + Dispatchers.Main) }
    // mpv decodes everything, so nothing transcodes unless the "Direct play up to" setting caps the height.
    override val transcodeHeight = 2160
    // At 100% scale a poster is about 150 pixels wide, and one 400 wide takes 1 MB of memory. The largest scale of the
    // screens connected at the start decides, since the window can move between them.
    override val posterWidth by lazy {
        val screens = if (GraphicsEnvironment.isHeadless()) emptyArray() else GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices
        val scale = screens.maxOfOrNull { screen -> screen.defaultConfiguration.defaultTransform.scaleX } ?: 1.0
        if (scale <= 1.25) 240 else 400
    }
    override val downloads = null

    override fun configure(options: JellyfinOptions.Builder) {
        val savedId = store["deviceId"] as String?
        val id = if (savedId != null) {
            savedId
        } else {
            val newId = UUID.randomUUID().toString()
            store.edit { put("deviceId", newId) }
            newId
        }
        // Not InetAddress.getLocalHost(), which resolves the name and can stall for seconds where that fails, as in a sandbox.
        val computerName: String? = System.getenv("COMPUTERNAME")
        val name = if (computerName != null) {
            computerName
        } else {
            val hostname = catching { File("/proc/sys/kernel/hostname").readText().trim() }.getOrNull()
            if (hostname.isNullOrEmpty()) "Desktop" else hostname
        }
        options.deviceInfo = DeviceInfo(id, name)
    }

    // The desktop has no background job scheduler, so push unsynced progress now, while the app runs.
    override fun scheduleHousekeeping() { scope.launch { App.server.flush() } }
    override fun askNotifications() {}
    override fun decoderSummary(): String? = null
    override fun setAudioDelay(ms: Int) { App.prefs.audioDelayMs = ms }
    override fun bufferBytes() = DesktopMedia.bufferBytes()
    override fun evictBuffer() = DesktopMedia.evict()
    override fun clearBuffer() = DesktopMedia.clearBuffer()
    /** The images being prefetched. Two prefetches at once ask for the same posters, and Coil would decode them twice. */
    private val prefetching = ConcurrentHashMap.newKeySet<String>()

    override fun prefetchImages(urls: List<String>, diskOnly: Boolean) {
        ComposeHost.registerImageLoader()
        val ctx = PlatformContext.INSTANCE
        val loader = SingletonImageLoader.get(ctx)
        val networkPolicy = if (diskOnly) CachePolicy.DISABLED else CachePolicy.ENABLED
        // Not enqueue(), which starts every request on the UI thread.
        for (url in urls) {
            if (!prefetching.add(url)) continue
            scope.launch(Dispatchers.Default) {
                try {
                    loader.execute(
                        ImageRequest.Builder(ctx)
                            .data(url)
                            .size(Size.ORIGINAL)
                            .networkCachePolicy(networkPolicy)
                            .build()
                    )
                } finally {
                    prefetching.remove(url)
                }
            }
        }
    }
}
