package finimal.core

data class EpisodeRef(val id: String, val state: PlayState?)

/**
 * Episodes "keep next N" wants on disk. [episodes] are in season order with specials removed.
 * The anchor is the most recently played episode; it stays in the window while unfinished.
 * With nothing played, the window is the first [n] episodes.
 */
fun keepNextWindow(episodes: List<EpisodeRef>, n: Int): List<String> {
    require(n >= 0)
    var anchor = -1
    var latest = Long.MIN_VALUE
    // A bulk mark can give every episode the same date. The last one wins.
    for ((index, episode) in episodes.withIndex()) {
        val date = episode.state?.lastPlayedMs ?: continue
        if (date >= latest) {
            latest = date
            anchor = index
        }
    }
    val start = anchor + 1
    val count = minOf(n, episodes.size - start)
    val unfinished = anchor >= 0 && episodes[anchor].state?.played == false
    val window = ArrayList<String>(count + if (unfinished) 1 else 0)
    if (unfinished) window.add(episodes[anchor].id)
    for (i in start until start + count) window.add(episodes[i].id)
    return window
}

/** Auto-downloaded episodes to delete: played and outside the window. */
fun keepNextDeletions(autoDownloaded: Set<String>, episodes: List<EpisodeRef>, window: List<String>): List<String> {
    val toDelete = episodes.filter { episode ->
        episode.id in autoDownloaded && episode.id !in window && episode.state?.played == true
    }
    return toDelete.map { it.id }
}
