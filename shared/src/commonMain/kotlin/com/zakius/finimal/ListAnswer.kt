package com.zakius.finimal

import java.util.zip.CRC32
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.HttpMethod
import org.jellyfin.sdk.api.client.RawResponse
import org.jellyfin.sdk.model.ClientInfo
import org.jellyfin.sdk.model.DeviceInfo
import org.jellyfin.sdk.model.api.BaseItemDto

/** A list and the server's answer it was decoded from. [known] when that is the answer the app already had. */
class ListAnswer(val items: List<BaseItemDto>, val digest: String?, val body: ByteArray?, val known: Boolean = false)

/** Two 32-bit checksums, enough to notice a change. SHA-1 took a fifth as long as the decoding it is there to skip. */
internal fun digestOf(body: ByteArray): String {
    val crc = CRC32()
    crc.update(body)
    return "${crc.value} ${body.contentHashCode()}"
}

/** Thrown out of the SDK's call, which would otherwise decode the answer. */
internal class SameAnswer : RuntimeException(null, null, false, false)

/** [api], except that a request throws [SameAnswer] when its answer has the digest [known]. */
internal class ComparingClient(private val api: ApiClient, private val known: String?) : ApiClient() {
    var body: ByteArray? = null
        private set
    var digest: String? = null
        private set

    override suspend fun request(
        method: HttpMethod,
        pathTemplate: String,
        pathParameters: Map<String, Any?>,
        queryParameters: Map<String, Any?>,
        requestBody: Any?,
    ): RawResponse {
        // The SDK reads the answer in one blocking call, which a cancelled coroutine doesn't stop: a list left behind
        // kept downloading. Interrupting the thread that reads makes OkHttp close the connection.
        val response = try {
            runInterruptible(Dispatchers.IO) {
                runBlocking { api.request(method, pathTemplate, pathParameters, queryParameters, requestBody) }
            }
        } catch (e: Exception) {
            // The SDK reports the interrupted read as a timeout, which would pass for an unreachable server.
            currentCoroutineContext().ensureActive()
            throw e
        }
        val answered = digestOf(response.body)
        digest = answered
        body = response.body
        if (answered == known) throw SameAnswer()
        return response
    }

    override val baseUrl get() = api.baseUrl
    override val accessToken get() = api.accessToken
    override val clientInfo get() = api.clientInfo
    override val deviceInfo get() = api.deviceInfo
    override val httpClientOptions get() = api.httpClientOptions
    override val webSocket get() = api.webSocket

    override fun update(baseUrl: String?, accessToken: String?, clientInfo: ClientInfo, deviceInfo: DeviceInfo) =
        api.update(baseUrl, accessToken, clientInfo, deviceInfo)
}
