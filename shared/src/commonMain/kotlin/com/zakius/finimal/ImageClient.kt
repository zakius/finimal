package com.zakius.finimal

import coil3.annotation.ExperimentalCoilApi
import coil3.network.DeDupeConcurrentRequestStrategy
import coil3.network.NetworkClient
import coil3.network.NetworkFetcher
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.okhttp.asNetworkClient
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrl

private const val IMAGES_AT_ONCE = 16

/**
 * Both platforms' image fetcher. Images share the API client's connections but get their own dispatcher, so a grid of
 * posters loads in parallel without queuing behind or ahead of API calls. A poster that scrolls into view while its
 * prefetch is still loading joins that download.
 */
@OptIn(ExperimentalCoilApi::class)
fun imageFetcher() = NetworkFetcher.Factory(
    networkClient = {
        val http = App.http.newBuilder().dispatcher(Dispatcher().apply {
            maxRequests = 64
            maxRequestsPerHost = IMAGES_AT_ONCE
        }).build()
        ImageClient(http)
    },
    concurrentRequestStrategy = ::DeDupeConcurrentRequestStrategy,
)

/**
 * Loads [IMAGES_AT_ONCE] images at a time from each server. A server that stopped answering doesn't hold up another one's.
 *
 * A poster scrolled away gives up its place in the queue, but a request that was sent runs to its end. A fast scroll drops
 * over a hundred posters a second: if each one's request were sent and then aborted, the replies already on their way
 * would fill a slow link until every request timed out.
 */
class ImageClient(http: Call.Factory) : NetworkClient {
    private val client = http.asNetworkClient()
    private val slots = ConcurrentHashMap<String, Semaphore>()

    override suspend fun <T> executeRequest(request: NetworkRequest, block: suspend (NetworkResponse) -> T): T {
        val slot = slots.computeIfAbsent(request.url.toHttpUrl().host) { Semaphore(IMAGES_AT_ONCE) }
        return slot.withPermit {
            withContext(NonCancellable) { client.executeRequest(request, block) }
        }
    }
}

/**
 * Runs [load] for the [ahead] items after [lastVisible], of [count], as the list scrolls. Loads of items that leave that
 * window are cancelled: posters scrolled past would hold up the ones on screen.
 */
suspend fun loadAhead(lastVisible: Flow<Int>, count: Int, ahead: Int, load: suspend (Int) -> Unit) = coroutineScope {
    val loads = HashMap<Int, Job>()
    lastVisible.collect { last ->
        val wanted = last + 1..minOf(last + ahead, count - 1)
        for (i in loads.keys.filter { it !in wanted }) loads.remove(i)?.cancel()
        for (i in wanted) {
            if (i !in loads) loads[i] = launch { load(i) }
        }
    }
}
