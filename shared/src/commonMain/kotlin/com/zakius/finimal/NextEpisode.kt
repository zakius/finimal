package com.zakius.finimal

import finimal.core.Scratch
import finimal.core.catching
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.model.api.BaseItemDto

/** The first frame needs less. The rest plays while the file's next bytes arrive. */
private const val START_BYTES = 8_000_000L

/** Where files keep their index: tens of kilobytes in an mkv, up to about 2 MB in the mp4 of a 45-minute episode. */
private const val END_BYTES = 2_000_000L

/** The most [fetchOpening] adds to the buffer: two whole chunks at the start and two at the end. */
const val MAX_OPENING_BYTES = 16L * 1024 * 1024

/** A fetch that gets nothing for this long is given up: the server refuses the file or is gone. */
private const val STALLED_MS = 15_000L

/** Whether the file is on disk from [margin] bytes before the [position] (0 to 1) to its end. */
fun Scratch.Entry.reachesEnd(position: Double, margin: Long): Boolean {
    val size = length
    if (size <= 0) return false
    val from = ((size * position).toLong() - margin).coerceAtLeast(0)
    return from + contiguous(from) >= size
}

/**
 * Fetches the bytes a player reads first of the episode [nextId] into [scratch], so that it opens at once. Runs while the
 * one before it plays, and starts only once [buffered] says that one needs the network no more. Cancelling it stops the
 * fetch at once.
 *
 * [entryFor] gives the scratch entry the episode will play from, or null when it shouldn't be fetched.
 */
suspend fun fetchOpening(nextId: String, scratch: Scratch, buffered: suspend () -> Boolean, entryFor: (BaseItemDto) -> Scratch.Entry?) {
    // The wait comes first: right after a seek, the player may still tell its old position.
    do delay(1_000) while (!buffered())
    withContext(Dispatchers.IO) {
        val item = AppCache.getCachedItem(nextId)
            ?: catching { AppCache.fetchOrJoinItem(nextId, unsynced = false) }.getOrNull()
            ?: return@withContext
        val size = item.mediaSources?.firstOrNull()?.size ?: return@withContext
        val entry = entryFor(item) ?: return@withContext
        val chunkSize = scratch.chunkSize.toLong()
        val lastChunk = (size - 1) / chunkSize
        val start = 0L..minOf((START_BYTES - 1) / chunkSize, lastChunk)
        val end = (size - END_BYTES).coerceAtLeast(0) / chunkSize..lastChunk
        for (chunks in listOf(start, end)) {
            fun missing() = chunks.any { i -> entry.contiguous(i * chunkSize) < minOf(chunkSize, size - i * chunkSize) }
            if (!missing()) continue
            if (App.platform.isMetered) return@withContext
            val demand = try {
                entry.demand(chunks.first * chunkSize, (chunks.last - chunks.first + 1) * chunkSize, Scratch.Priority.DOWNLOAD)
            } catch (e: IllegalStateException) {
                // The buffer evicted the entry in the meantime.
                return@withContext
            }
            demand.use {
                var bytes = entry.bytes()
                var idleMs = 0L
                while (missing()) {
                    delay(500)
                    if (App.platform.isMetered) return@withContext
                    val now = entry.bytes()
                    idleMs = if (now == bytes) idleMs + 500 else 0
                    if (idleMs >= STALLED_MS) return@withContext
                    bytes = now
                }
            }
        }
    }
}
