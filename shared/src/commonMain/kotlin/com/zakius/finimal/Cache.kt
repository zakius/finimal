package com.zakius.finimal

import finimal.core.catching
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.ImageType

/**
 * Thread-safe, account-scoped in-memory cache and speculative preloader for lists, full items and media segments.
 *
 * Cleared on every login, logout and account switch so one account's data never appears under another.
 * Respects Sync rules: fresh network entries may skip redundant back-to-back fetches (e.g. Series -> Season),
 * while stale entries or disk snapshots still display on Frame 1 and refresh in the background.
 */
object AppCache {
    class ListEntry(
        val items: List<BaseItemDto>,
        val fromNetwork: Boolean,
        val fetchedAtMs: Long,
        val localChangesAtFetch: Int,
        /** Of the server's answer that [items] came from, for [Server.answer]. */
        val digest: String?,
    )

    class ItemEntry(
        val item: BaseItemDto,
        val fetchedAtMs: Long,
        val localChangesAtFetch: Int,
    )

    private class SegmentsEntry(
        val segments: List<org.jellyfin.sdk.model.api.MediaSegmentDto>,
        val fetchedAtMs: Long,
    )

    private class ListPrefetch(val localChangesAtStart: Int, val answer: Deferred<Result<ListAnswer>>)

    /** A running request for the whole list of a library that has no copy here. */
    class FirstList(val key: List<Any?>, val localChangesAtStart: Int, val answer: Deferred<ListAnswer>)

    private val lock = Any()
    private val generation = AtomicInteger(0)

    private val lists = object : LinkedHashMap<List<Any?>, ListEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<List<Any?>, ListEntry>) = size > 64
    }
    // Apart from the rest, so that a tour of the series, four lists each, doesn't push out a library, the slowest list to get.
    private val libraryViews = HashMap<List<Any?>, ListEntry>()
    private fun isLibraryView(key: List<Any?>) = key.size == 6 && key[5] == ""
    private val items = object : LinkedHashMap<List<Any?>, ItemEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<List<Any?>, ItemEntry>) = size > 64
    }
    private val segments = object : LinkedHashMap<List<Any?>, SegmentsEntry>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<List<Any?>, SegmentsEntry>) = size > 64
    }

    private val inFlightItems = ConcurrentHashMap<List<Any?>, Deferred<BaseItemDto>>()
    private val inFlightSegments = ConcurrentHashMap<List<Any?>, Deferred<List<org.jellyfin.sdk.model.api.MediaSegmentDto>>>()
    private val inFlightLists = ConcurrentHashMap<List<Any?>, ListPrefetch>()
    private val inFlightPrefetches = ConcurrentHashMap<Any, Job>()
    private var firstList: FirstList? = null // Under [lock].

    private fun accountPrefix(): Pair<String?, String?> = App.prefs.baseUrl to App.prefs.userId
    fun listKey(vararg parts: Any?): List<Any?> {
        val (base, user) = accountPrefix()
        return buildList(parts.size + 2) {
            add(base)
            add(user)
            for (p in parts) add(p)
        }
    }
    private fun itemKey(id: String): List<Any?> {
        val (base, user) = accountPrefix()
        return listOf(base, user, id)
    }

    fun getList(key: List<Any?>): ListEntry? = synchronized(lock) { if (isLibraryView(key)) libraryViews[key] else lists[key] }

    fun putList(
        key: List<Any?>,
        list: List<BaseItemDto>,
        fromNetwork: Boolean,
        localChanges: Int = App.localChangesCount,
        fetchedAtMs: Long = System.currentTimeMillis(),
        digest: String? = null,
    ) {
        // Grouped before taking the lock, which the UI thread waits for.
        val bySeason = if (key.size == 4 && key[3] == "episodes") list.groupBy { it.seasonId } else emptyMap()
        synchronized(lock) {
            val target = if (isLibraryView(key)) libraryViews else lists
            val existing = target[key]
            if (!fromNetwork && existing != null && existing.fromNetwork) return
            target[key] = ListEntry(list, fromNetwork, fetchedAtMs, localChanges, digest)
            for ((seasonId, eps) in bySeason) {
                if (seasonId == null) continue
                val seasonKey = listOf(key[0], key[1], seasonId.toString())
                val prevSeason = lists[seasonKey]
                if (!fromNetwork && prevSeason != null && prevSeason.fromNetwork) continue
                lists[seasonKey] = ListEntry(eps, fromNetwork, fetchedAtMs, localChanges, digest = null)
            }
        }
    }

    /**
     * [fetched], with every item that is already in [shown] or in another view of the same library replaced by that object:
     * each sort and filter of a library then costs a list of references, not another copy of every item. Slow for a big
     * library, so not for the UI thread.
     */
    fun shareItems(key: List<Any?>, shown: List<BaseItemDto>?, fetched: List<BaseItemDto>): List<BaseItemDto> {
        val others = synchronized(lock) { libraryViews.filterKeys { k -> k != key && k.take(3) == key.take(3) }.values }
        val fullest = others.maxWithOrNull(compareBy({ it.items.size }, { it.fetchedAtMs }))
        return keepUnchanged(shown, keepUnchanged(fullest?.items, fetched))
    }

    /** True when [entry] was just fetched from the network with no local state changes or pending sync since. */
    fun isListFresh(entry: ListEntry, maxAgeMs: Long = 5_000L): Boolean =
        entry.fromNetwork &&
            (System.currentTimeMillis() - entry.fetchedAtMs) < maxAgeMs &&
            entry.localChangesAtFetch == App.localChangesCount &&
            !App.server.hasPendingWork()

    /**
     * Derives a library view (different sort, unplayed filter, or in-library search) from an already cached unfiltered copy
     * of the same library, to show while the authoritative server fetch runs. Takes several frames for a big library.
     */
    fun deriveLibraryList(
        baseUrl: String?,
        userId: String?,
        libraryId: String,
        sort: Sort,
        unplayed: Boolean,
        query: String,
    ): List<BaseItemDto>? {
        val source: List<BaseItemDto> = synchronized(lock) {
            var best: ListEntry? = null
            for ((k, v) in libraryViews) {
                if (k[0] == baseUrl && k[1] == userId && k[2] == libraryId && k[4] == false) {
                    if (best == null || (v.fromNetwork && !best.fromNetwork) || (v.fromNetwork == best.fromNetwork && v.fetchedAtMs > best.fetchedAtMs)) {
                        best = v
                    }
                }
            }
            best?.items
        } ?: return null

        val pending = if (!unplayed || App.pendingLoadedEmpty()) emptyMap() else App.pending.all()
        fun isPlayed(item: BaseItemDto): Boolean {
            val local = if (pending.isEmpty()) null else pending[item.id.toString()]
            return if (local != null) local.played else item.userData?.played == true
        }

        val trimmed = query.trim()
        if (trimmed.isNotEmpty()) {
            val matches = source.filterTo(ArrayList()) {
                it.name?.contains(trimmed, ignoreCase = true) == true && (!unplayed || !isPlayed(it))
            }
            matches.sortWith(compareByDescending<BaseItemDto> { it.name?.startsWith(trimmed, ignoreCase = true) == true }
                .then(byName))
            return matches
        }

        val filtered = if (unplayed) source.filter { !isPlayed(it) } else source
        return when (sort) {
            Sort.NAME -> filtered.sortedWith(byName)
            Sort.ADDED -> {
                if (filtered.isNotEmpty() && filtered.all { it.dateCreated == null }) return null
                filtered.sortedWith(compareByDescending<BaseItemDto> { it.dateCreated }.then(byName))
            }
            Sort.RELEASED -> {
                if (filtered.isNotEmpty() && filtered.all { it.premiereDate == null && it.productionYear == null }) return null
                filtered.sortedWith(byRelease.then(byName))
            }
        }
    }

    private val byName = Comparator<BaseItemDto> { a, b ->
        compareNames(a.sortName ?: a.name.orEmpty(), b.sortName ?: b.name.orEmpty())
    }

    // Fold only the common prefix. Keep full Unicode lowercasing for contextual and expanding mappings.
    private fun compareNames(a: String, b: String): Int {
        for (i in 0 until minOf(a.length, b.length)) {
            if (a[i].code > 127 || b[i].code > 127) return a.lowercase().compareTo(b.lowercase())
            if (a[i] == b[i]) continue
            val diff = a[i].lowercaseChar() - b[i].lowercaseChar()
            if (diff != 0) return diff
        }
        return a.length.compareTo(b.length)
    }

    private val byRelease = Comparator<BaseItemDto> { a, b ->
        val left = a.premiereDate
        val right = b.premiereDate
        // Four-digit ISO dates have the same ordering as their timestamps.
        if (left != null && right != null && left.year in 0..9999 && right.year in 0..9999) {
            right.compareTo(left)
        } else {
            val first = a.premiereDate?.toString() ?: a.productionYear?.toString().orEmpty()
            val second = b.premiereDate?.toString() ?: b.productionYear?.toString().orEmpty()
            second.compareTo(first)
        }
    }

    fun getCachedItem(itemId: String): BaseItemDto? = synchronized(lock) { items[itemKey(itemId)]?.item }

    fun getFreshItem(itemId: String, maxAgeMs: Long = 15_000L): BaseItemDto? = synchronized(lock) {
        val entry = items[itemKey(itemId)] ?: return null
        if (System.currentTimeMillis() - entry.fetchedAtMs < maxAgeMs && entry.localChangesAtFetch == App.localChangesCount) {
            entry.item
        } else {
            null
        }
    }

    fun putItem(itemId: String, item: BaseItemDto, localChanges: Int = App.localChangesCount) {
        val key = itemKey(itemId)
        synchronized(lock) {
            items[key] = ItemEntry(item, System.currentTimeMillis(), localChanges)
        }
    }

    /**
     * Returns [itemId] immediately from cache when fresh, joins an in-flight prefetch if one is running, or fetches
     * once from the server and caches the result.
     */
    suspend fun fetchOrJoinItem(itemId: String, unsynced: Boolean): BaseItemDto {
        val gen = generation.get()
        val key = itemKey(itemId)
        if (!unsynced) {
            getFreshItem(itemId)?.let { return it }
            val existing = inFlightItems[key]
            if (existing != null && existing.isActive) {
                return try {
                    existing.await()
                } catch (e: CancellationException) {
                    if (generation.get() != gen) throw e
                    fetchOrJoinItem(itemId, unsynced = false)
                }
            }
            val created = App.platform.scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                val changes = App.localChangesCount
                val loaded = App.server.item(itemId, unsynced = false)
                if (generation.get() == gen) {
                    synchronized(lock) { items[key] = ItemEntry(loaded, System.currentTimeMillis(), changes) }
                }
                loaded
            }
            val active = inFlightItems.putIfAbsent(key, created) ?: created
            if (active === created) {
                created.invokeOnCompletion { inFlightItems.remove(key, created) }
                created.start()
            } else {
                created.cancel()
            }
            return active.await()
        }
        val changes = App.localChangesCount
        val loaded = App.server.item(itemId, unsynced = true)
        if (generation.get() == gen) {
            synchronized(lock) { items[key] = ItemEntry(loaded, System.currentTimeMillis(), changes) }
        }
        return loaded
    }

    fun getCachedSegments(itemId: String, maxAgeMs: Long = 300_000L): List<org.jellyfin.sdk.model.api.MediaSegmentDto>? =
        synchronized(lock) {
            val entry = segments[itemKey(itemId)] ?: return null
            if (System.currentTimeMillis() - entry.fetchedAtMs < maxAgeMs) entry.segments else null
        }

    suspend fun fetchOrJoinSegments(itemId: String): List<org.jellyfin.sdk.model.api.MediaSegmentDto> {
        getCachedSegments(itemId)?.let { return it }
        val gen = generation.get()
        val key = itemKey(itemId)
        val existing = inFlightSegments[key]
        if (existing != null && existing.isActive) return existing.await()
        val created = App.platform.scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val loaded = App.server.segments(itemId)
            if (generation.get() == gen) {
                synchronized(lock) { segments[key] = SegmentsEntry(loaded, System.currentTimeMillis()) }
            }
            loaded
        }
        val active = inFlightSegments.putIfAbsent(key, created) ?: created
        if (active === created) {
            created.invokeOnCompletion { inFlightSegments.remove(key, created) }
            created.start()
        } else {
            created.cancel()
        }
        return active.await()
    }

    /**
     * Asks the server for a list ahead of its screen, which can take the answer over with [joinPrefetch]. Only with no
     * progress to push: the answer would lack it. If a play state changes here while it loads ([changes] is the count
     * from before), don't store the answer: the screen's own list from after the push may already be there.
     */
    private fun CoroutineScope.prefetchList(
        key: List<Any?>,
        held: ListEntry?,
        changes: Int,
        fetch: suspend Server.(ApiClient) -> List<BaseItemDto>,
    ): Deferred<Result<ListAnswer>> {
        val answer = async(start = CoroutineStart.LAZY) { catching { App.server.answer(held, fetch) } }
        val prefetch = ListPrefetch(changes, answer)
        inFlightLists[key] = prefetch
        answer.invokeOnCompletion { inFlightLists.remove(key, prefetch) }
        answer.start()
        return answer
    }

    /**
     * The answer of the prefetch now asking for this list, if there is one and no play state changed here since it
     * started. Null also when that prefetch is cancelled: the caller then asks for itself. It doesn't after a failure:
     * with the server unreachable, the user would wait for a second timeout before seeing why.
     */
    suspend fun joinPrefetch(key: List<Any?>): Result<ListAnswer>? {
        val prefetch = inFlightLists[key] ?: return null
        if (prefetch.localChangesAtStart != App.localChangesCount || App.server.hasPendingWork()) return null
        return try {
            prefetch.answer.await()
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            null
        }
    }

    /**
     * Asks for the whole list of a library that has no copy here, or takes over the running request for it.
     * The request runs on when its screen is left or refreshed: on a slow link, a user going in and out of films would
     * otherwise start it again each time and never get the list. Only one runs: another library's first list stops it.
     */
    fun fetchFirstList(key: List<Any?>, localChanges: Int, fetch: suspend Server.(ApiClient) -> List<BaseItemDto>): FirstList {
        val gen = generation.get()
        synchronized(lock) {
            val running = firstList
            if (running != null && running.key == key) return running
            running?.answer?.cancel()
            val answer = App.platform.scope.async(Dispatchers.IO) {
                val fetched = App.server.answer(null, fetch)
                val shared = shareItems(key, shown = null, fetched.items)
                // The account may have changed since the screen made [key], also just before this request.
                val sameAccount = synchronized(lock) {
                    val same = generation.get() == gen && key.take(2) == listKey()
                    if (same) putList(key, shared, fromNetwork = true, localChanges = localChanges, digest = fetched.digest)
                    same
                }
                if (sameAccount) ListSnapshots.write(key, fetched)
                fetched
            }
            val started = FirstList(key, localChanges, answer)
            firstList = started
            answer.invokeOnCompletion { synchronized(lock) { if (firstList === started) firstList = null } }
            return started
        }
    }

    /**
     * Speculatively reads saved disk snapshots for [libraryIds] into memory and pre-decodes their top posters into
     * Coil's memory cache (disk-only on metered networks), so tapping a library paints immediately with zero spinner.
     */
    fun prefetchLibrariesFromDisk(libraryIds: List<String>) {
        if (libraryIds.isEmpty() || !App.prefs.loggedIn) return
        val gen = generation.get()
        val (base, user) = accountPrefix()
        val key = listOf("libs-disk", base, user, libraryIds)
        launchSpeculative(key) {
            fun prefetchPosters(urls: List<String>) {
                if (urls.isNotEmpty() && generation.get() == gen) {
                    App.platform.prefetchImages(urls, diskOnly = App.platform.isMetered)
                }
            }
            val otherPosters = ArrayList<String>()
            for ((index, id) in libraryIds.take(4).withIndex()) {
                if (generation.get() != gen) return@launchSpeculative
                val sort = App.prefs.librarySort(id)
                val unplayed = App.prefs.libraryUnplayed(id)
                val cacheKey = listOf(base, user, id, sort, unplayed, "")
                val existing = getList(cacheKey)
                val list = existing?.items ?: ListSnapshots.read(cacheKey)?.let { disk ->
                    val shared = shareItems(cacheKey, shown = null, disk.items)
                    if (generation.get() == gen) putList(cacheKey, shared, fromNetwork = false, digest = disk.digest)
                    shared
                }
                if (list == null) continue
                if (index == 0) {
                    // The likeliest library to open: its posters don't wait for the other lists to be read.
                    prefetchPosters(list.take(15).mapNotNull { App.server.imageUrl(it) })
                } else {
                    otherPosters += list.take(6).mapNotNull { App.server.imageUrl(it) }
                }
            }
            prefetchPosters(otherPosters.take(9))
        }
    }

    /**
     * On unmetered networks, speculatively refreshes the top libraries after Libraries itself has synced, so opening
     * a library has network-fresh data and warm posters already ready.
     */
    fun prefetchLibrariesNetwork(libraryIds: List<String>) {
        if (libraryIds.isEmpty() || !App.prefs.loggedIn || App.platform.isMetered) return
        val gen = generation.get()
        val (base, user) = accountPrefix()
        val key = listOf("libs-net", base, user, libraryIds.take(2))
        launchSpeculative(key) {
            // An answer that arrives before the saved list is read can't be recognised as the same, and is decoded too.
            inFlightPrefetches[listOf("libs-disk", base, user, libraryIds)]?.join()
            for ((index, id) in libraryIds.take(2).withIndex()) {
                if (generation.get() != gen) return@launchSpeculative
                val sort = App.prefs.librarySort(id)
                val unplayed = App.prefs.libraryUnplayed(id)
                val cacheKey = listOf(base, user, id, sort, unplayed, "")
                synchronized(lock) { firstList }?.takeIf { it.key == cacheKey }?.answer?.join()
                val existing = getList(cacheKey)
                if (existing != null && isListFresh(existing, maxAgeMs = 30_000L)) continue
                val changes = App.localChangesCount
                if (App.server.hasPendingWork()) return@launchSpeculative
                val answer = prefetchList(cacheKey, existing, changes) { api -> items(id, sort, unplayed, "", api) }.await().getOrNull()
                    ?: return@launchSpeculative
                if (generation.get() != gen || App.localChangesCount != changes) return@launchSpeculative
                val list = shareItems(cacheKey, getList(cacheKey)?.items, answer.items)
                putList(cacheKey, list, fromNetwork = true, localChanges = changes, digest = answer.digest)
                ListSnapshots.write(cacheKey, answer)
                if (index == 0) {
                    val urls = list.take(18).mapNotNull { App.server.imageUrl(it) }
                    if (urls.isNotEmpty()) App.platform.prefetchImages(urls, diskOnly = false)
                }
            }
        }
    }

    /** Speculatively loads a series's seasons & episodes (disk first, then network if unmetered). */
    fun prefetchSeries(seriesId: String) {
        if (!App.prefs.loggedIn) return
        val gen = generation.get()
        val (base, user) = accountPrefix()
        val seasonsKey = listOf(base, user, seriesId)
        val episodesKey = listOf(base, user, seriesId, "episodes")
        launchSpeculative(listOf("series", base, user, seriesId)) {
            if (getList(seasonsKey) == null) {
                ListSnapshots.read(seasonsKey)?.let {
                    if (generation.get() == gen) putList(seasonsKey, it.items, fromNetwork = false, digest = it.digest)
                }
            }
            if (getList(episodesKey) == null) {
                ListSnapshots.read(episodesKey)?.let {
                    if (generation.get() == gen) putList(episodesKey, it.items, fromNetwork = false, digest = it.digest)
                }
            }
            if (App.platform.isMetered) return@launchSpeculative
            val seasonsCached = getList(seasonsKey)
            val episodesCached = getList(episodesKey)
            val fetchSeasons = seasonsCached == null || !isListFresh(seasonsCached, maxAgeMs = 30_000L)
            val fetchEpisodes = episodesCached == null || !isListFresh(episodesCached, maxAgeMs = 30_000L)
            if (!fetchSeasons && !fetchEpisodes) return@launchSpeculative
            val changes = App.localChangesCount
            if (App.server.hasPendingWork()) return@launchSpeculative
            val sJob = if (fetchSeasons) prefetchList(seasonsKey, seasonsCached, changes) { api -> seasons(seriesId, api) } else null
            val eJob = if (fetchEpisodes) prefetchList(episodesKey, episodesCached, changes) { api -> episodes(seriesId, api = api) } else null
            val s = sJob?.await()?.getOrNull()
            val e = eJob?.await()?.getOrNull()
            if (generation.get() != gen || App.localChangesCount != changes) return@launchSpeculative
            if (s != null) {
                putList(seasonsKey, s.items, fromNetwork = true, localChanges = changes, digest = s.digest)
                ListSnapshots.write(seasonsKey, s)
            }
            if (e != null) {
                putList(episodesKey, e.items, fromNetwork = true, localChanges = changes, digest = e.digest)
                ListSnapshots.write(episodesKey, e)
            }
        }
    }

    /**
     * Speculatively prefetches a playable item's full metadata, media segments, and (on unmetered Android) its
     * sideloaded subtitles so tapping Continue / Play / Play next starts playback without serial network stalls.
     */
    fun prefetchPlayable(itemId: String, includeSubtitles: Boolean = true) {
        if (!App.prefs.loggedIn) return
        val gen = generation.get()
        val (base, user) = accountPrefix()
        launchSpeculative(listOf("play", base, user, itemId)) {
            val segJob = launch { catching { fetchOrJoinSegments(itemId) } }
            val loaded = catching { fetchOrJoinItem(itemId, unsynced = false) }.getOrNull()
            if (loaded != null && includeSubtitles && !App.platform.isMetered && generation.get() == gen) {
                catching { App.platform.prefetchSubtitles(loaded) }
            }
            segJob.join()
        }
    }

    fun prefetchEpisodeThumbnails(episodes: List<BaseItemDto>, focusIndex: Int = 0, count: Int = 10) {
        if (episodes.isEmpty()) return
        val start = (focusIndex - 2).coerceAtLeast(0)
        val end = (start + count).coerceAtMost(episodes.size)
        val urls = (start until end).mapNotNull { i -> App.server.imageUrl(episodes[i], ImageType.PRIMARY, 320) }
        if (urls.isNotEmpty()) App.platform.prefetchImages(urls, diskOnly = App.platform.isMetered)
    }

    private fun launchSpeculative(key: Any, block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) {
        if (inFlightPrefetches[key]?.isActive == true) return
        val job = App.platform.scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                inFlightPrefetches.remove(key)
            }
        }
        val prev = inFlightPrefetches.putIfAbsent(key, job)
        if (prev == null) job.start() else job.cancel()
    }

    /** Clears every cached entry and cancels all in-flight speculative requests (called on account switch / logout). */
    fun clear() {
        generation.incrementAndGet()
        synchronized(lock) {
            lists.clear()
            libraryViews.clear()
            items.clear()
            segments.clear()
            firstList?.answer?.cancel()
            firstList = null
        }
        inFlightItems.values.forEach { it.cancel() }
        inFlightItems.clear()
        inFlightSegments.values.forEach { it.cancel() }
        inFlightSegments.clear()
        inFlightLists.clear() // Their requests end with the prefetches that made them.
        inFlightPrefetches.values.forEach { it.cancel() }
        inFlightPrefetches.clear()
    }
}
