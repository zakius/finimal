package com.zakius.finimal

import finimal.core.PlayState
import finimal.core.catching
import finimal.core.shouldPush
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.BaseItemDto

/** A shorter queue is pushed in a few round trips. Fetching beside it would gain little and hold up the real list. */
private const val LONG_QUEUE = 20

/**
 * [Server.flush] for a list with nothing to show yet. While a long queue is pushed, [fetch] asks for the list as the
 * server has it and [show] gets it, unless the push ends first. That list is older than the push, so it is for display
 * only: the caller fetches again afterwards, and never caches or saves this one (docs/design.md, Sync rule 6).
 */
suspend fun CoroutineScope.flushShowing(fetch: suspend Server.(ApiClient) -> List<BaseItemDto>, show: (List<BaseItemDto>) -> Unit): Throwable? {
    val server = App.server
    if (!server.hasPendingWork()) return null
    // Read before the fetch, so it holds every state the answer may lack. On App.disk, after the stop of a player just left,
    // and because the first use of App.pending reads its file.
    val store = withContext(App.disk) { App.pending }
    val pending = withContext(App.disk) { store.all() }
    if (pending.size < LONG_QUEUE) return server.flush()
    val early = launch {
        // Errors are left to the push and the fetch after it, which meet the same ones.
        // Through [Server.answer], which stops the download when the push ends first.
        val list = catching { server.answer(null, fetch).items }.getOrNull() ?: return@launch
        // A playback start dates the item on the server, and then its pending state here again. The date read before would lose.
        val latest = pending + withContext(App.disk) { store.all() }
        show(withContext(Dispatchers.Default) { withStates(list, latest) })
    }
    try {
        return server.flush()
    } finally {
        early.cancel()
    }
}

/**
 * [list] as the server will have it once [pending] is pushed, by the same newer-wins rule. Rows draw pending states on
 * top anyway, but those are gone as soon as the push ends, and a row would show its old state until the next fetch.
 */
fun withStates(list: List<BaseItemDto>, pending: Map<String, PlayState>): List<BaseItemDto> = list.map { item ->
    val local = pending[item.id.toString()]
    val server = item.userData
    if (local == null || server == null || !shouldPush(local, server.toPlayState())) return@map item
    val playedMs = local.lastPlayedMs
    val date = if (playedMs == null) null else LocalDateTime.ofInstant(Instant.ofEpochMilli(playedMs), ZoneId.systemDefault())
    item.copy(userData = server.copy(playbackPositionTicks = local.positionTicks, played = local.played, lastPlayedDate = date))
}
