package com.zakius.finimal.desktop

import com.sun.management.ThreadMXBean
import com.zakius.finimal.*
import finimal.core.*
import java.io.IOException
import java.lang.management.ManagementFactory
import java.nio.file.Files
import java.time.LocalDateTime
import java.util.UUID
import kotlin.random.Random
import org.jellyfin.sdk.model.api.*

@Volatile private var sink: Any? = null

private fun bench(name: String, count: Int, action: () -> Any?) {
    val selected = System.getProperty("bench")
    if (selected != null && name != selected) return
    val bean = ManagementFactory.getThreadMXBean() as ThreadMXBean
    val times = mutableListOf<Long>()
    val bytes = mutableListOf<Long>()
    repeat(14) { round ->
        val allocated = bean.currentThreadAllocatedBytes
        val start = System.nanoTime()
        repeat(count) { sink = action() }
        val elapsed = System.nanoTime() - start
        val used = bean.currentThreadAllocatedBytes - allocated
        if (round >= 5) {
            times.add(elapsed / count)
            bytes.add(used / count)
        }
    }
    println("BENCH $name ${times.sorted()[4]} ${bytes.sorted()[4]}")
}

private class Store : KeyValueStore {
    val data = mutableMapOf<String, Any?>()
    override fun get(key: String) = data[key]
    override fun keys() = data.keys.toSet()
    override fun edit(block: MutableMap<String, Any?>.() -> Unit) {
        data.block()
    }
}

fun main() {
    val store = Store()
    val dir = Files.createTempDirectory("bench").toFile()
    App.platform = object : Platform by DesktopPlatform {
        override val store = store
        override val appFiles = dir
        override val appCache = dir
    }
    val prefs = App.prefs
    repeat(4) { prefs.login("test", "token-$it", "user-$it", "Viewer $it") }
    prefs.setPin("user-3", "1234")
    val account = prefs.accounts().last()
    App.pending
    val date = LocalDateTime.of(2020, 1, 1, 0, 0)
    val movies = List(1000) {
        BaseItemDto(id = UUID(0, it.toLong()), type = BaseItemKind.MOVIE,
            name = if (it % 3 == 0) "Film $it" else "Another Movie $it",
            dateCreated = date.plusDays((it % 50).toLong()), premiereDate = date.plusDays(it.toLong()))
    }.shuffled(Random(42))
    AppCache.putList(listOf("test", "user-3", "movies", Sort.NAME, false, ""), movies, true)
    fun library(sort: Sort, query: String = "", unplayed: Boolean = false) =
        AppCache.deriveLibraryList("test", "user-3", "movies", sort, unplayed, query)
    bench("name", 10) { library(Sort.NAME) }
    bench("added", 10) { library(Sort.ADDED) }
    bench("released", 5) { library(Sort.RELEASED) }
    bench("search", 20) { library(Sort.NAME, "movie") }
    bench("unplayed-search", 50) { library(Sort.NAME, "film 11", true) }
    val episodes = List(200) { BaseItemDto(id = UUID(1, it.toLong()), type = BaseItemKind.EPISODE, parentIndexNumber = 1) }
    bench("continue", 200) { upNext(episodes) }
    bench("next", 1000) { nextEpisode(episodes[90], episodes) }
    val refs = episodes.mapIndexed { i, ep -> EpisodeRef(ep.id.toString(), if (i < 100) PlayState(0, true, i.toLong()) else null) }
    val window = keepNextWindow(refs, 5)
    val auto = refs.map { it.id }.toSet()
    bench("window", 500) { keepNextWindow(refs, 5) }
    bench("cleanup", 500) { keepNextDeletions(auto, refs, window) }
    val cache = List(60) { CacheEntry("$it", 1000, it.toLong(), it % 4 == 0) }.shuffled(Random(1))
    bench("buffer", 1000) { evictionOrder(cache, 50000) }
    bench("evict", 1000) { evictionOrder(cache, 30000) }
    val starts = List(32) { it * 60000L }
    bench("seek", 100000) { chapterSeek(starts, 720500, true) }
    bench("time", 2000) { formatMs(4145000) }
    val single = episodes.first().copy(chapters = listOf(ChapterInfo(0L, "Intro", null, date, null)))
    bench("chapters", 50000) { chapters(single) }
    fun sub(index: Int, lang: String, text: Boolean, external: Boolean = false, forced: Boolean = false) = MediaStream(
        type = MediaStreamType.SUBTITLE, index = index, language = lang, isTextSubtitleStream = text, isExternal = external,
        isInterlaced = false, isDefault = false, isForced = forced, isHearingImpaired = false, isOriginal = false, supportsExternalStream = text,
    )

    val source = MediaSourceInfo(
        mediaStreams = listOf(sub(2, "eng", text = true), sub(3, "jpn", text = false), sub(4, "pol", text = true, external = true)),
        protocol = org.jellyfin.sdk.model.api.MediaProtocol.FILE, type = org.jellyfin.sdk.model.api.MediaSourceType.DEFAULT,
        isRemote = false, readAtNativeFramerate = false, ignoreDts = false, ignoreIndex = false, genPtsInput = false,
        supportsTranscoding = true, supportsDirectStream = true, supportsDirectPlay = true, isInfiniteStream = false,
        requiresOpening = false, requiresClosing = false, requiresLooping = false, supportsProbing = true,
        transcodingSubProtocol = org.jellyfin.sdk.model.api.MediaStreamProtocol.HTTP, hasSegments = false,
    )
    val item = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.EPISODE, mediaSources = listOf(source))
    val lang = SubtitleChoice.Language("en")
    bench("subtitle", 20000) { startSubtitle(source, null) }
    bench("burn", 1000) { burnInIndex(source, lang) }
    bench("language", 5000) { sameLanguage("eng", "eng") }
    bench("sideload", 20000) { sideloadedSubs(item, false) }
    bench("unlock", 200) { prefs.pinMatches(account, "1234") }
    bench("accounts", 2000) { Prefs(store).accounts() }
    repeat(30) { prefs.setKeepNext("series-$it", it % 5) }
    repeat(5) { prefs.learnChoppy("codec-$it", 1000L) }
    bench("keep-series", 500) { prefs.keepNextSeries() }
    bench("codecs", 1000) { prefs.learnedCodecs() }
    bench("port", 10000) { defaultPortFor("Media.Home") }
    bench("connect", 10000) { serverCandidates("media.test/jellyfin", "1234") }
    bench("form", 10000) { splitServerAddress("https://media.test/jellyfin") }
    val failure = IllegalStateException(IOException())
    bench("retry", 50000) { unreachable(failure) }
    bench("backoff", 100000) { reconnectDelayMs(2, 0, 5000) }
    dir.deleteRecursively()
}
