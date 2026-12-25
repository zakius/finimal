package com.zakius.finimal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.exception.TimeoutException
import org.jellyfin.sdk.api.client.extensions.authenticationApi
import org.jellyfin.sdk.api.client.extensions.imageApi
import org.jellyfin.sdk.api.client.extensions.libraryApi
import org.jellyfin.sdk.api.client.extensions.systemApi
import org.jellyfin.sdk.api.client.extensions.userApi
import org.jellyfin.sdk.api.client.extensions.mediaSegmentApi
import org.jellyfin.sdk.api.client.extensions.sessionApi
import org.jellyfin.sdk.api.client.extensions.showApi
import org.jellyfin.sdk.api.client.extensions.userDataApi
import org.jellyfin.sdk.api.client.extensions.userViewApi
import org.jellyfin.sdk.api.okhttp.OkHttpFactory
import org.jellyfin.sdk.createJellyfin
import org.jellyfin.sdk.model.ClientInfo
import org.jellyfin.sdk.model.api.AuthenticateUserByName
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import org.jellyfin.sdk.model.api.CollectionType
import org.jellyfin.sdk.model.api.ImageFormat
import org.jellyfin.sdk.model.api.ImageType
import org.jellyfin.sdk.model.api.ItemFields
import org.jellyfin.sdk.model.api.ItemSortBy
import org.jellyfin.sdk.model.api.MediaSegmentDto
import org.jellyfin.sdk.model.api.MediaSegmentType
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.PlayMethod
import org.jellyfin.sdk.model.api.PlaybackOrder
import org.jellyfin.sdk.model.api.PlaybackProgressInfo
import org.jellyfin.sdk.model.api.PlaybackStartInfo
import org.jellyfin.sdk.model.api.PlaybackStopInfo
import org.jellyfin.sdk.model.api.RepeatMode
import org.jellyfin.sdk.model.api.SortOrder
import org.jellyfin.sdk.model.api.UpdateUserItemDataDto
import org.jellyfin.sdk.model.api.UserItemDataDto
import finimal.core.PendingStore
import finimal.core.PlayState
import finimal.core.ResumeRules
import finimal.core.catching
import finimal.core.idleStop
import finimal.core.shouldPush
import finimal.core.serverCandidates
import finimal.core.triesNextCandidate

enum class Sort(val label: String, val by: ItemSortBy, val order: SortOrder) {
    NAME("Name", ItemSortBy.SORT_NAME, SortOrder.ASCENDING),
    ADDED("Date added", ItemSortBy.DATE_CREATED, SortOrder.DESCENDING),
    RELEASED("Release date", ItemSortBy.PREMIERE_DATE, SortOrder.DESCENDING),
}

/**
 * All server traffic. Next Up and Resume endpoints are never called: the "restart from episode 1"
 * bugs in other clients come from them (see docs/design.md).
 */
class Server {
    private val prefs = App.prefs
    private val jellyfin = createJellyfin {
        clientInfo = ClientInfo("finimal", App.platform.versionName)
        App.platform.configure(this)
        apiClientFactory = OkHttpFactory(App.http.newBuilder().addNetworkInterceptor(closeErrorAnswers).addNetworkInterceptor { chain ->
            val response = chain.proceed(chain.request())
            // Not headers.getDate: its SimpleDateFormat loads every locale's calendar rules, 1.7 MB, on the first answer.
            val date = catching { DateTimeFormatter.RFC_1123_DATE_TIME.parse(response.header("Date")) }.getOrNull()
            if (date != null) setClock(Instant.from(date).toEpochMilli())
            response
        }.build())
    }
    val api = jellyfin.createApi(prefs.baseUrl, prefs.token)

    private class Owner(val userId: UUID, val api: ApiClient, val pending: PendingStore)

    private val playApis = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, ApiClient>()

    private fun owner(): Owner? = synchronized(App) {
        val base = prefs.baseUrl ?: return null
        val token = prefs.token ?: return null
        val user = prefs.userId ?: return null
        val ownerId = UUID.fromString(user)
        val playApi = playApis.getOrPut(base to token) { jellyfin.createApi(base, token) }
        Owner(ownerId, playApi, App.pending)
    }

    @Volatile private var clockOffsetMs = prefs.clockOffsetMs

    // The Date header has whole-second precision and the response took time to arrive, so smaller changes are noise.
    private fun setClock(serverMs: Long) {
        val offset = serverMs - System.currentTimeMillis()
        if (abs(offset - clockOffsetMs) > CLOCK_NOISE_MS) {
            clockOffsetMs = offset
            prefs.clockOffsetMs = offset
        }
    }

    /**
     * The current time on the server's clock. The offset is kept across restarts for offline plays. Play dates
     * are compared with dates other devices sent, so a phone clock an hour fast would otherwise beat a later
     * play elsewhere.
     */
    fun now() = System.currentTimeMillis() + clockOffsetMs

    private val itemLocks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
    private fun itemLock(id: String) = itemLocks.computeIfAbsent(id) { Mutex() }

    private val inFlightRecords = AtomicInteger(0)
    private val recordVersion = AtomicLong(0)

    /** True when unsynced local play states exist or a record write is still queued on [App.disk]. */
    fun hasPendingWork(): Boolean = inFlightRecords.get() > 0 || !App.pendingLoadedEmpty()

    /** The SDK's HTTP calls block the calling thread. */
    private suspend fun <T> io(block: suspend CoroutineScope.() -> T): T = withContext(Dispatchers.IO, block)

    val loggedIn get() = prefs.loggedIn
    private val userId get() = UUID.fromString(prefs.userId)

    /** Tries each address [serverCandidates] builds from the form fields, moving to the next only when one can't connect. */
    suspend fun login(server: String, port: String, username: String, password: String) {
        val credentials = AuthenticateUserByName(username, password)
        val tries = serverCandidates(server, port)
        require(tries.isNotEmpty()) { "No server address" }
        for ((i, base) in tries.withIndex()) {
            try {
                return login(base, credentials)
            } catch (e: Exception) {
                if (i == tries.lastIndex || !triesNextCandidate(e, noAnswer = unreachable(e))) throw e
            }
        }
    }

    private suspend fun login(base: String, credentials: AuthenticateUserByName) {
        api.update(baseUrl = base, accessToken = null)
        val auth = try {
            io { api.authenticationApi.authenticateUserByName(credentials).content }
        } catch (e: Exception) {
            api.update(baseUrl = prefs.baseUrl, accessToken = prefs.token)
            throw e
        }
        recorded.clear()
        AppCache.clear()
        synchronized(App) {
            val token = auth.accessToken!!
            val user = auth.user!!
            prefs.login(base, token, user.id.toString(), user.name.orEmpty())
        }
        recordVersion.incrementAndGet() // A running flush pushes the other account's states, so it is not one to join.
        api.update(baseUrl = base, accessToken = auth.accessToken)
        App.downloads?.accountChanged()
        App.sessionExpired = false
        App.expiredUserName = null
    }

    /** Another saved account takes over; its lists, downloads and unsynced progress are its own. */
    fun switchTo(a: Account) {
        recorded.clear()
        AppCache.clear()
        synchronized(App) { prefs.switchTo(a) }
        recordVersion.incrementAndGet() // As in login.
        api.update(accessToken = a.token)
        App.downloads?.accountChanged()
        App.sessionExpired = false
        App.expiredUserName = null
    }

    /** Removes the current account. */
    fun logout() {
        synchronized(App) { prefs.logout() }
        dropSession()
    }

    /** Not under the App lock: downloads take a lock of their own, and holding that one they ask for App's. */
    private fun dropSession() {
        recorded.clear()
        AppCache.clear()
        ListSnapshots.clear()
        api.update(accessToken = null)
        App.downloads?.accountChanged()
    }

    /** The server refused the token: ends the session, but keeps the account's name and PIN for the next login. */
    fun expire() {
        synchronized(App) {
            if (!loggedIn) return // Another request was refused first. A second pass would clear the name the login shows.
            val name = prefs.accounts().firstOrNull { it.userId == prefs.userId }?.name
            App.expiredUserName = name?.ifBlank { null }
            prefs.endSession()
        }
        dropSession()
        App.sessionExpired = true
    }

    suspend fun userName(): String = io { api.userApi.getCurrentUser().content.name.orEmpty() }

    /**
     * The list [fetch] asks for with the one request it makes through the client it is given. When the server's answer
     * is the one [held] came from, this is the held list and the answer isn't decoded: a library's is several hundred KB,
     * and between two visits it rarely changes.
     */
    suspend fun answer(held: AppCache.ListEntry?, fetch: suspend Server.(ApiClient) -> List<BaseItemDto>): ListAnswer {
        val client = ComparingClient(api, held?.digest)
        return try {
            val items = fetch(client)
            ListAnswer(items, client.digest, client.body)
        } catch (_: SameAnswer) {
            ListAnswer(held!!.items, held.digest, client.body, known = true)
        }
    }

    suspend fun libraries(api: ApiClient = this.api): List<BaseItemDto> =
        io { api.userViewApi.getUserViews(userId).content.items }
            .filter { it.collectionType == CollectionType.MOVIES || it.collectionType == CollectionType.TVSHOWS }

    /** In server order: only the first [limit], or all. A search without one stops at [LIBRARY_SEARCH_LIMIT] or [SEARCH_LIMIT]. */
    suspend fun items(
        parentId: String?,
        sort: Sort,
        unplayedOnly: Boolean,
        search: String,
        api: ApiClient = this.api,
        limit: Int? = null,
    ): List<BaseItemDto> =
        io { api.libraryApi.getItems(
            userId = userId,
            parentId = if (parentId != null) UUID.fromString(parentId) else null,
            recursive = true,
            includeItemTypes = listOf(BaseItemKind.MOVIE, BaseItemKind.SERIES),
            fields = listOf(ItemFields.DATE_CREATED, ItemFields.SORT_NAME),
            sortBy = listOf(sort.by, ItemSortBy.SORT_NAME),
            sortOrder = listOf(sort.order, SortOrder.ASCENDING),
            isPlayed = if (unplayedOnly) false else null,
            searchTerm = search.ifBlank { null },
            limit = when {
                limit != null || search.isBlank() -> limit
                parentId != null -> LIBRARY_SEARCH_LIMIT
                else -> SEARCH_LIMIT
            },
            enableUserData = true,
            enableTotalRecordCount = false,
            enableImageTypes = listOf(ImageType.PRIMARY),
            imageTypeLimit = 1,
        ).content.items }

    /**
     * Full item (media sources included) with play state from [userData], or from [newestUserData] when the item has an
     * [unsynced] state of its own.
     */
    suspend fun item(id: String, unsynced: Boolean = false): BaseItemDto = io {
        val uuid = UUID.fromString(id)
        val dto = async { api.libraryApi.getItem(uuid, userId).content }
        val data = if (unsynced) newestUserData(uuid) else userData(uuid)
        val full = dto.await().copy(userData = data)
        // The server's state wins when it has caught up with ours or is newer. A state without a date wins too:
        // marking an item unplayed clears its date, and our own plays always carry one.
        val server = data.toPlayState()
        if (server != null) {
            val serverMs = server.lastPlayedMs
            val localMs = recorded[id]?.lastPlayedMs ?: Long.MAX_VALUE
            if (serverMs == null || serverMs >= localMs) recorded.remove(id)
        }
        full
    }

    /**
     * Play state through the list endpoint. On 12.3.0 the single-item endpoints (`/Items/{id}`,
     * `/UserItems/{id}/UserData`) kept serving a pre-rescan state after a media file was replaced,
     * while list endpoints and the database were right. Resuming from that would jump back into a
     * finished episode.
     */
    private suspend fun userData(id: UUID) = userData(listOf(id))[id]

    /**
     * The newer of the item's pending state and the server's, so that playing it doesn't wait for everything else a
     * flush has to push. The pending state still goes out with the flush, or is dropped here when the server's is newer.
     *
     * Under [itemLock], because until [report] returns, a change recorded meanwhile looks older than the report. The
     * local state is returned with the item, because a flush may confirm it before the caller looks at what is pending.
     */
    private suspend fun newestUserData(uuid: UUID): UserItemDataDto? {
        val id = uuid.toString()
        return itemLock(id).withLock {
            val owner = owner()
            val local = withContext(App.disk) { owner?.pending?.get(id) }
            if (owner == null || local == null) return@withLock userData(uuid)
            val data = userData(owner.api, owner.userId, listOf(uuid))[uuid]
            if (shouldPush(local, data.toPlayState())) {
                val ms = local.lastPlayedMs
                val date = if (ms == null) null else LocalDateTime.ofInstant(Instant.ofEpochMilli(ms), systemZone)
                data?.copy(playbackPositionTicks = local.positionTicks, played = local.played, lastPlayedDate = date)
            } else {
                confirm(owner, id, local)
                data
            }
        }
    }

    /** Fetches in chunks because every ID goes in the query string, and servers and proxies cap its length at around 8 KB. */
    suspend fun userData(ids: List<UUID>): Map<UUID, UserItemDataDto?> = userData(api, userId, ids)

    private suspend fun userData(api: ApiClient, userId: UUID, ids: List<UUID>): Map<UUID, UserItemDataDto?> = io {
        ids.chunked(100).flatMap { chunk ->
            val items = api.libraryApi.getItems(
                userId = userId,
                ids = chunk,
                enableUserData = true,
                enableImages = false,
                enableTotalRecordCount = false,
            ).content.items
            items.map { item -> item.id to item.userData }
        }.toMap()
    }

    suspend fun seasons(seriesId: String, api: ApiClient = this.api): List<BaseItemDto> =
        io { api.showApi.getSeasons(UUID.fromString(seriesId), userId, enableUserData = true, enableImages = false).content.items }

    /**
     * All episodes of a series in season order, or only one season's. [sources] adds media sources (with file sizes)
     * and the overview, which stored downloads need.
     */
    suspend fun episodes(seriesId: String, seasonId: String? = null, sources: Boolean = false, api: ApiClient = this.api): List<BaseItemDto> =
        io { api.showApi.getEpisodes(
            UUID.fromString(seriesId),
            userId,
            fields = if (sources) listOf(ItemFields.OVERVIEW, ItemFields.MEDIA_SOURCES) else emptyList(),
            seasonId = if (seasonId != null) UUID.fromString(seasonId) else null,
            enableImageTypes = listOf(ImageType.PRIMARY),
            imageTypeLimit = 1,
            enableUserData = true,
        ).content.items }

    /** True when the server answers at all. If it does, a playback failure lies with the file, not the network. */
    suspend fun reachable(): Boolean = io {
        val error = catching { api.systemApi.getPublicSystemInfo() }.exceptionOrNull()
        if (error == null) true else !transient(error)
    }

    /** Intro, recap and credits, where a server plugin has detected them. */
    suspend fun segments(id: String): List<MediaSegmentDto> = io {
        api.mediaSegmentApi.getItemSegments(UUID.fromString(id), listOf(MediaSegmentType.INTRO, MediaSegmentType.RECAP, MediaSegmentType.OUTRO)).content.items
    }

    /** Null when the item has no such image, so no request is made. The tag changes with the image, which keeps caches fresh. */
    fun imageUrl(item: BaseItemDto, type: ImageType = ImageType.PRIMARY, width: Int = App.platform.posterWidth): String? {
        val tag = item.imageTags?.get(type) ?: return null
        val base = api.baseUrl
        var template = imageUrls
        if (template == null || template.base != base || template.type != type || template.width != width) {
            template = ImageUrls(base, type, width, sdkImageUrl(ID_SLOT, type, width, TAG_SLOT))
            imageUrls = template
        }
        return template.url(item.id, tag) ?: sdkImageUrl(item.id, type, width, tag)
    }

    private fun sdkImageUrl(id: UUID, type: ImageType, width: Int, tag: String) =
        api.imageApi.getItemImageUrl(id, type, maxWidth = width, tag = tag, format = ImageFormat.WEBP, quality = 80)

    /**
     * Image URLs that differ only in the item and the tag, filled into one the SDK made. The SDK parses the whole URL
     * each time, which was a third of the cost of composing a poster.
     */
    private class ImageUrls(val base: String?, val type: ImageType, val width: Int, sample: String) {
        private val beforeId = sample.substringBefore(ID_SLOT.toString())
        private val beforeTag = sample.substringAfter(ID_SLOT.toString()).substringBefore(TAG_SLOT)
        private val afterTag = sample.substringAfterLast(TAG_SLOT)

        /** Null for a tag that would need escaping. Jellyfin's are hexadecimal. */
        fun url(id: UUID, tag: String): String? {
            for (c in tag) if (c !in 'a'..'z' && c !in 'A'..'Z' && c !in '0'..'9') return null
            return beforeId + id + beforeTag + tag + afterTag
        }
    }
    @Volatile private var imageUrls: ImageUrls? = null

    fun streamUrl(id: String, mediaSourceId: String) =
        "${prefs.baseUrl}/Videos/$id/stream?static=true&mediaSourceId=$mediaSourceId&ApiKey=${prefs.token}"

    // A fixed H.264/AAC transcode at 8 Mbps, no taller than direct play allows. The server drops embedded subtitles, so
    // players load text subtitles separately ([sideloadedSubs]) and a picture subtitle ([burnInIndex]) is burned in.
    // [playSession] also goes in the stop report, so leaving the player ends the server's ffmpeg job at once.
    fun transcodeUrl(id: String, mediaSourceId: String, audioIndex: Int?, burnInIndex: Int?, playSession: String): String {
        val base = prefs.baseUrl
        val maxHeight = prefs.maxHeight
        val height = if (maxHeight > 0) maxHeight else App.platform.transcodeHeight
        val audio = if (audioIndex != null) "&audioStreamIndex=$audioIndex" else ""
        val burnIn = if (burnInIndex != null) "&subtitleStreamIndex=$burnInIndex&subtitleMethod=Encode" else ""
        return "$base/Videos/$id/master.m3u8?mediaSourceId=$mediaSourceId&videoCodec=h264&audioCodec=aac" +
            "&maxAudioChannels=2&maxHeight=$height&videoBitrate=8000000&audioBitrate=192000&playSessionId=$playSession" +
            audio + burnIn + "&ApiKey=${prefs.token}"
    }

    fun subtitleUrl(id: String, mediaSourceId: String, stream: MediaStream) =
        "${prefs.baseUrl}/Videos/$id/$mediaSourceId/Subtitles/${stream.index}/0/Stream.${subtitleExt(stream)}?ApiKey=${prefs.token}"

    /**
     * The server dates an unplayed item when its playback starts and keeps the old position. A local state still waiting
     * for its push would look older than that and be dropped, so it is dated again.
     */
    suspend fun reportStart(id: String, mediaSourceId: String, positionTicks: Long, transcoding: Boolean, playSession: String) = io {
        val owner = owner() ?: return@io
        itemLock(id).withLock {
            catching {
                owner.api.sessionApi.reportPlaybackStart(
                    PlaybackStartInfo(
                        itemId = UUID.fromString(id), mediaSourceId = mediaSourceId, positionTicks = positionTicks,
                        canSeek = true, isPaused = false, isMuted = false,
                        playMethod = if (transcoding) PlayMethod.TRANSCODE else PlayMethod.DIRECT_PLAY,
                        repeatMode = RepeatMode.REPEAT_NONE, playbackOrder = PlaybackOrder.DEFAULT, playSessionId = playSession,
                    )
                )
            }.onSuccess { dateAgain(owner, id, reported = null) }
        }
    }

    /** Saves locally first, then tells the server. A failed report leaves the local entry for [flush]. */
    suspend fun reportProgress(id: String, mediaSourceId: String, positionTicks: Long, paused: Boolean, transcoding: Boolean, serverPlayed: Boolean, playSession: String) = io {
        val (owner, state) = record(id) { PlayState(positionTicks, knownPlayed(id, serverPlayed), now()) }
        if (owner == null) return@io
        report(owner, id, state) {
            owner.api.sessionApi.reportPlaybackProgress(
                PlaybackProgressInfo(
                    itemId = UUID.fromString(id), mediaSourceId = mediaSourceId, positionTicks = positionTicks,
                    canSeek = true, isPaused = paused, isMuted = false,
                    playMethod = if (transcoding) PlayMethod.TRANSCODE else PlayMethod.DIRECT_PLAY,
                    repeatMode = RepeatMode.REPEAT_NONE, playbackOrder = PlaybackOrder.DEFAULT, playSessionId = playSession,
                )
            )
        }
    }

    /**
     * Sends the report of [state] unless a newer local change replaced it while this waited for [itemLock].
     * The server dates a report on arrival, so a change recorded while the request was out would look older
     * than the report and never be pushed. That change is dated again once the request returns.
     */
    private suspend fun report(owner: Owner, id: String, state: PlayState, send: suspend () -> Unit) {
        itemLock(id).withLock {
            if (owner.pending.get(id) != state) return@withLock
            catching { send() }.onSuccess { confirm(owner, id, state) }
            dateAgain(owner, id, reported = state)
        }
    }

    /** Dates the pending state of [id] after the report that just returned, unless it is the [reported] one. */
    private suspend fun dateAgain(owner: Owner, id: String, reported: PlayState?) = withContext(App.disk) {
        val newer = owner.pending.get(id)
        if (newer != null && newer != reported) {
            // The arrival date is on the server's clock, which now() tracks only to within CLOCK_NOISE_MS.
            owner.pending.replace(id, newer, newer.copy(lastPlayedMs = now() + CLOCK_NOISE_MS))
            recordVersion.incrementAndGet()
        }
    }

    /**
     * Queues the local save on [App.disk] before returning, so a list opened right after this flushes it,
     * then reports the stop. It always sends a position, because without one the server marks the item played at 0.
     *
     * [idle]: the player sat still since its last report (paused, no seek). That report already saved this
     * position, and another device may have played on since, so the stop keeps the report's date ([idleStop])
     * and ends the server's session as failed, which leaves the server's play state alone.
     */
    fun reportStop(id: String, mediaSourceId: String, positionTicks: Long, runtimeTicks: Long?, serverPlayed: Boolean, idle: Boolean, playSession: String) {
        inFlightRecords.incrementAndGet()
        App.platform.scope.launch(App.disk) {
            val owner: Owner?
            val state: PlayState?
            try {
                if (idle) {
                    owner = owner()
                    val pending = App.pending.get(id)
                    state = idleStop(pending, positionTicks, runtimeTicks)
                    if (state != null && state != pending) recordOnDisk(id, state)
                } else {
                    val previous = knownPlayed(id, serverPlayed)
                    state = ResumeRules.onStop(PlayState(0, previous, null), positionTicks, runtimeTicks, now())
                    owner = recordOnDisk(id, state)
                }
            } finally {
                inFlightRecords.decrementAndGet()
            }
            io {
                if (owner != null) {
                    val stop = PlaybackStopInfo(itemId = UUID.fromString(id), mediaSourceId = mediaSourceId, positionTicks = positionTicks, playSessionId = playSession, failed = idle)
                    if (idle) {
                        // An idle stop confirms nothing: its pending state, if any, goes out with the next flush, which compares dates.
                        // As a failed stop it leaves the server's play state alone, so no change recorded meanwhile needs a new date.
                        itemLock(id).withLock { catching { owner.api.sessionApi.reportPlaybackStopped(stop) } }
                    } else if (state != null) {
                        // Skipped when superseded. The server then ends the playback session on its own.
                        report(owner, id, state) { owner.api.sessionApi.reportPlaybackStopped(stop) }
                    }
                }
                App.platform.scheduleHousekeeping()
            }
        }
    }

    /** Bumped on every local play-state change; [localState] reads it so rows redraw without a refetch. */
    val localChanges: Int get() = App.localChanges

    private val recorded = java.util.concurrent.ConcurrentHashMap<String, PlayState>()

    private fun knownPlayed(id: String, serverPlayed: Boolean): Boolean {
        val latest = App.pending.get(id) ?: recorded[id]
        return latest?.played ?: serverPlayed
    }

    private fun recordOnDisk(id: String, state: PlayState): Owner? {
        val owner = owner()
        recorded[id] = state
        val pending = owner?.pending ?: App.pending
        pending.put(id, state)
        recordVersion.incrementAndGet()
        App.bumpLocalChanges()
        App.downloads?.rememberState(id, state)
        return owner
    }

    /**
     * Every local play-state change goes through here: it is queued for the server and kept with the download
     * for offline resume. [newState] runs on [App.disk], so it reads now() and the played flag in the order
     * changes are recorded, and a later change always has the later date. Returns the account the state was
     * queued for, or null when logged out, in which case the state waits in the last account's file.
     */
    private suspend fun record(id: String, newState: () -> PlayState): Pair<Owner?, PlayState> {
        inFlightRecords.incrementAndGet()
        return try {
            withContext(App.disk) {
                val state = newState()
                recordOnDisk(id, state) to state
            }
        } finally {
            inFlightRecords.decrementAndGet()
        }
    }

    /** Records many states in one atomic disk write and one Compose invalidation. [newStates] runs on [App.disk], as in [record]. */
    private suspend fun recordAll(newStates: () -> Map<String, PlayState>): Owner? {
        inFlightRecords.incrementAndGet()
        return try {
            withContext(App.disk) {
                val entries = newStates()
                val owner = owner()
                recorded.putAll(entries)
                val pending = owner?.pending ?: App.pending
                pending.putAll(entries)
                recordVersion.incrementAndGet()
                App.bumpLocalChanges()
                // One synced file per downloaded episode. The rows don't wait for them: they read the pending state, which
                // stays until a flush confirms it, and a flush starts on App.disk after this task.
                val downloads = App.downloads
                if (downloads != null) {
                    for ((id, state) in entries) downloads.rememberState(id, state)
                }
                owner
            }
        } finally {
            inFlightRecords.decrementAndGet()
        }
    }

    /**
     * "Start over" as a saved position of 0, so a restored back stack never restarts the item a second time. [item]
     * comes from a list fetched after the last push (or beside it, with [withStates]), or from a download refreshed the
     * same way, so its played flag is newer than [recorded], which another device may have changed since.
     */
    suspend fun startOver(item: BaseItemDto) {
        val id = item.id.toString()
        val serverPlayed = item.userData?.played ?: false
        record(id) { PlayState(0, App.pending.get(id)?.played ?: serverPlayed, now()) }
    }

    private fun confirm(owner: Owner, id: String, state: PlayState) {
        owner.pending.confirm(id, state)
        App.bumpLocalChanges()
    }

    /**
     * Takes [ids] in season order. Each gets its own date, a millisecond apart, so the newest one is where a
     * viewer would pick up: the last one marked played, or the first one marked unplayed.
     */
    suspend fun setPlayed(ids: List<String>, played: Boolean) {
        if (ids.isEmpty()) return
        recordAll {
            val now = now()
            val entries = LinkedHashMap<String, PlayState>(ids.size)
            ids.forEachIndexed { i, id ->
                val stepsBack = if (played) ids.lastIndex - i else i
                entries[id] = PlayState(0, played, now - stepsBack)
            }
            entries
        }
        flush()
    }

    private val flushSyncLock = Any()
    private class ActiveFlush(val version: Long, val network: Any?, val result: Deferred<Throwable?>)
    private var activeFlush: ActiveFlush? = null

    /**
     * Pushes pending states; the newer LastPlayedDate wins. One failing item doesn't hold up the
     * rest. An item the server doesn't have (deleted, or from a server logged into before) is
     * dropped, and a rejected token ends the session. An unreachable server stops the whole flush
     * rather than timing out once per item. Returns the first failure, null when all went through.
     *
     * Fast-paths to null when nothing is pending or queued on [App.disk], and coalesces concurrent
     * callers when no new local state was recorded or queued since the running flush started.
     * A caller on another network doesn't join, because the running flush may hang on a connection of the old one.
     *
     * A flush that was already waiting for the running one when that found the server unreachable returns the same
     * failure, so changes made during an outage don't time out one after another. Its states stay pending, and a flush
     * asked for after the failure, or on another network, tries the server again.
     */
    suspend fun flush(): Throwable? {
        if (!hasPendingWork()) return null
        // A record still queued on App.disk hasn't changed the version yet, but the running flush may have read without it.
        // Read before the version: a record changes the version before it leaves this count.
        val recording = inFlightRecords.get() > 0
        val version = recordVersion.get()
        val network = App.platform.network
        val joined = synchronized(flushSyncLock) {
            val running = activeFlush
            if (running != null && running.version == version && running.network == network && !recording && running.result.isActive) {
                running.result
            } else {
                val created = App.platform.scope.async(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    runFlush()
                }
                activeFlush = ActiveFlush(version, network, created)
                created.invokeOnCompletion {
                    synchronized(flushSyncLock) {
                        if (activeFlush?.result === created) activeFlush = null
                    }
                }
                created
            }
        }
        joined.start()
        return joined.await()
    }

    private class Outage(val api: ApiClient, val network: Any?, val error: Throwable)

    /** How the last flush ended, when that was with an unreachable server. */
    @Volatile private var outage: Outage? = null

    private suspend fun runFlush(): Throwable? {
        val outageBefore = outage
        return flushing.withLock { flushUnlessUnreachable(outageBefore) }
    }

    /** [outageBefore] is [outage] from before this flush waited for its turn. */
    private suspend fun flushUnlessUnreachable(outageBefore: Outage?): Throwable? {
        val snapshot = withContext(App.disk) {
            if (App.pending.isEmpty()) return@withContext null
            val current = owner()
            if (current == null) null else current to current.pending.all()
        }
        if (snapshot == null) return null
        val (owner, pending) = snapshot
        if (pending.isEmpty()) return null
        val latest = outage
        val network = App.platform.network
        // Each account has its own client, so another account's failure is not shared.
        if (latest != null && latest !== outageBefore && latest.api === owner.api && latest.network == network) return latest.error
        val failure = pushAll(owner, pending)
        outage = if (failure != null && unreachable(failure)) Outage(owner.api, network, failure) else null
        return failure
    }

    private suspend fun pushAll(owner: Owner, pending: Map<String, PlayState>): Throwable? {
        fun expireOwner() {
            if (owner()?.api === owner.api) expire()
        }
        val serverStates = try {
            userData(owner.api, owner.userId, pending.keys.map(UUID::fromString))
        } catch (e: Exception) {
            if (e is InvalidStatusException && e.status == 401) expireOwner()
            return e
        }
        val confirmed = java.util.concurrent.ConcurrentHashMap<String, PlayState>()
        val firstFailure = AtomicReference<Throwable?>(null)
        val abortError = AtomicReference<Throwable?>(null)
        val aborted = AtomicBoolean(false)
        val semaphore = Semaphore(4)
        try {
            coroutineScope {
                pending.entries.map { (id, local) ->
                    async {
                        if (aborted.get()) return@async
                        semaphore.withPermit {
                            if (aborted.get()) return@withPermit
                            catching {
                                itemLock(id).withLock {
                                    val uuid = UUID.fromString(id)
                                    if (owner.pending.get(id) == local && shouldPush(local, serverStates[uuid].toPlayState())) {
                                        val lastPlayedMs = local.lastPlayedMs
                                        val lastPlayedDate = if (lastPlayedMs == null) null else LocalDateTime.ofInstant(Instant.ofEpochMilli(lastPlayedMs), ZoneId.systemDefault())
                                        owner.api.userDataApi.updateItemUserData(
                                            uuid, owner.userId,
                                            UpdateUserItemDataDto(
                                                playbackPositionTicks = local.positionTicks,
                                                played = local.played,
                                                lastPlayedDate = lastPlayedDate,
                                            ),
                                        )
                                    }
                                }
                            }.onSuccess {
                                confirmed[id] = local
                            }.onFailure { e ->
                                val status = (e as? InvalidStatusException)?.status
                                when (status) {
                                    404 -> confirmed[id] = local
                                    401 -> {
                                        expireOwner()
                                        abortError.compareAndSet(null, e)
                                        aborted.set(true)
                                    }
                                    else -> {
                                        firstFailure.compareAndSet(null, e)
                                        if (unreachable(e)) {
                                            abortError.compareAndSet(null, e)
                                            aborted.set(true)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }.awaitAll()
            }
        } finally {
            if (confirmed.isNotEmpty()) {
                owner.pending.confirmAll(confirmed)
                App.bumpLocalChanges()
            }
        }
        return abortError.get() ?: firstFailure.get()
    }

    private val flushing = Mutex()

    private companion object {
        const val CLOCK_NOISE_MS = 2_000L
        // Jellyfin sends only 100 search results when the request names no limit. A search runs at every pause in the
        // typing, so it has one. In a library the cached matches show meanwhile. Over all libraries the user waits for
        // the answer, and each 100 results take about 0.07 s at 2 Mbit/s.
        const val LIBRARY_SEARCH_LIMIT = 1_000
        const val SEARCH_LIMIT = 300
        val ID_SLOT = UUID(0x1111111111111111, 0x1111111111111111)
        const val TAG_SLOT = "TAGSLOT"
    }
}

private val systemZone: ZoneId = ZoneId.systemDefault()

// The SDK's LocalDateTime is in the device's time zone, not UTC. Reading it as UTC would shift every date
// by the zone offset and break the newer-wins rule.
fun UserItemDataDto?.toPlayState(): PlayState? {
    if (this == null) return null
    val date = lastPlayedDate
    val lastPlayedMs = if (date == null) null else date.atZone(systemZone).toInstant().toEpochMilli()
    return PlayState(playbackPositionTicks, played, lastPlayedMs)
}

/** The server state with any unsynced local state on top. The Boolean is true when the local state differs from the server's. */
fun BaseItemDto.localState(): Pair<PlayState?, Boolean> {
    App.localChanges // Reading this makes a composable caller redraw on the next local change.
    val local = if (App.pendingLoadedEmpty()) null else App.pending.get(id.toString())
    val state = local ?: userData.toPlayState()
    return Pair(state, local != null)
}

/** What a list row draws of an item's play state. An item without one counts as unplayed at the start. */
data class DisplayState(val positionTicks: Long, val played: Boolean, val unsynced: Boolean)

/** [localState] without the last-played date, whose time zone conversion is too slow to run for every row of a list. */
fun BaseItemDto.localDisplayState(): DisplayState {
    App.localChanges // Reading this makes a composable caller redraw on the next local change.
    val local = if (App.pendingLoadedEmpty()) null else App.pending.get(id.toString())
    if (local != null) return DisplayState(local.positionTicks, local.played, unsynced = true)
    return DisplayState(userData?.playbackPositionTicks ?: 0, userData?.played == true, unsynced = false)
}

fun subtitleExt(stream: MediaStream) = when (val c = stream.codec?.lowercase()) {
    "subrip", null -> "srt"
    "webvtt" -> "vtt"
    else -> c
}

/** No HTTP answer: a timeout, unknown host, refused connection or failed TLS. */
fun unreachable(e: Throwable): Boolean {
    if (e is TimeoutException) return true
    var cause: Throwable? = e
    while (cause != null) {
        if (cause is IOException) return true
        cause = cause.cause
    }
    return false
}

/** Worth retrying later: there was no answer, or the server had an internal error. */
fun transient(e: Throwable) = unreachable(e) || (e is InvalidStatusException && e.status >= 500)
