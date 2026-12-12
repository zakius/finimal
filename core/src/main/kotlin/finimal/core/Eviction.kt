package finimal.core

data class CacheEntry(val key: String, val bytes: Long, val lastAccessMs: Long, val pinned: Boolean)

/** Unpinned keys to remove, oldest first, until the unpinned total fits [limitBytes]. Downloads have no limit but the disk. */
fun evictionOrder(entries: List<CacheEntry>, limitBytes: Long, protectedKey: String? = null): List<String> {
    var total = entries.sumOf { if (it.pinned) 0L else it.bytes }
    if (total <= limitBytes) return emptyList()
    val out = mutableListOf<String>()
    val candidates = entries.filterTo(ArrayList()) { !it.pinned && it.key != protectedKey }
    candidates.sortWith { a, b -> a.lastAccessMs.compareTo(b.lastAccessMs) }
    for (e in candidates) {
        if (total <= limitBytes) break
        out += e.key
        total -= e.bytes
    }
    return out
}

/** The buffer limit, lowered so the volume keeps 2 GB or 5 % free, whichever is more. */
fun bufferLimit(limitBytes: Long, bufferedBytes: Long, freeBytes: Long, volumeBytes: Long): Long {
    val reserve = maxOf(2_000_000_000L, volumeBytes * 5 / 100)
    val room = bufferedBytes + freeBytes - reserve
    return minOf(limitBytes, room).coerceAtLeast(0)
}
