package com.zakius.finimal.desktop

import com.zakius.finimal.App
import com.zakius.finimal.MAX_OPENING_BYTES
import com.zakius.finimal.reachesEnd
import com.zakius.finimal.scratchKey
import finimal.core.CacheEntry
import finimal.core.Scratch
import finimal.core.ScratchServer
import finimal.core.bufferLimit
import finimal.core.evictionOrder
import java.io.File
import org.jellyfin.sdk.model.api.BaseItemDto

object DesktopMedia {
    val scratch: Scratch by lazy {
        Scratch(File(App.platform.appFiles, "scratch"), App.http).apply {
            onStorageFull = {
                val before = freeBytes()
                evict()
                freeBytes() > before
            }
        }
    }
    private val proxy by lazy { ScratchServer({ scratch }) }

    /** The key of what the player has open, which eviction never removes. */
    @Volatile var playing: String? = null

    private fun entry(item: BaseItemDto): Scratch.Entry {
        val source = item.mediaSources!!.first()
        val entry = scratch.entry(scratchKey(item))
        entry.source({ App.server.streamUrl(item.id.toString(), source.id!!) }, source.size)
        return entry
    }

    fun streamUrl(item: BaseItemDto): String {
        entry(item)
        return proxy.url(scratchKey(item))
    }

    private var buffer: Pair<String, Scratch.Demand>? = null

    /** Fills from byte [position] to the end while the player is open. A desktop doesn't need to save metered data. */
    @Synchronized
    fun startBuffer(item: BaseItemDto, position: Long) {
        val key = scratchKey(item)
        val current = buffer
        if (current != null && current.first == key) {
            current.second.moveTo(position)
            return
        }
        stopBuffer()
        buffer = key to entry(item).demand(position, Long.MAX_VALUE, Scratch.Priority.BUFFER)
    }

    @Synchronized
    fun stopBuffer() {
        buffer?.second?.close()
        buffer = null
        evict()
    }

    fun lengthOf(item: BaseItemDto) = scratch.entry(scratchKey(item)).length

    /** The time, in seconds, up to which the scratch holds data from [position] without a gap. Assumes bytes map to time linearly. */
    fun cachedUntil(item: BaseItemDto, position: Double, duration: Double): Double {
        val e = scratch.entry(scratchKey(item))
        val len = e.length
        if (len <= 0 || duration <= 0) return 0.0
        val start = (len * position / duration).toLong()
        return (start + e.contiguous(start)) * duration / len
    }

    /** Whether [item] can play from [position] (0 to 1) to its end without the network. */
    fun bufferedToEnd(item: BaseItemDto, position: Double) = scratch.entry(scratchKey(item)).reachesEnd(position, BUFFER_MARGIN_BYTES)

    /**
     * The entry [next] will play from after [current], or null when the buffer limit has no room for both: leaving
     * [current] would then evict what was fetched of [next].
     */
    fun entryForNext(next: BaseItemDto, current: BaseItemDto): Scratch.Entry? {
        val room = limit(bufferBytes())
        return if (lengthOf(current) + MAX_OPENING_BYTES <= room) entry(next) else null
    }

    private fun freeBytes(): Long {
        val dir = scratch.dir
        dir.mkdirs()
        return dir.usableSpace
    }

    fun bufferBytes(): Long = scratch.keys().sumOf { scratch.entry(it).bytes() }

    /** Deletes every non-playing scratch entry. */
    fun clearBuffer() {
        val active = playing
        scratch.keys()
            .filter { it != active }
            .forEach { scratch.delete(it) }
    }

    private fun limit(bufferedBytes: Long) =
        bufferLimit(App.prefs.cacheLimitGb * 1_000_000_000L, bufferedBytes, freeBytes(), scratch.dir.totalSpace)

    /** Deletes the oldest entries until within the buffer limit in Settings, keeping 2 GB or 5 % of the disk free, whichever is more. */
    fun evict() {
        val entries = scratch.keys().map { key ->
            val entry = scratch.entry(key)
            CacheEntry(key, entry.bytes(), entry.touched(), pinned = false)
        }
        evictionOrder(entries, limit(entries.sumOf { it.bytes }), playing).forEach { scratch.delete(it) }
    }
}
