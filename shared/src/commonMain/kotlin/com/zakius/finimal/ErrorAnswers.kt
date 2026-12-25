package com.zakius.finimal

import okhttp3.Interceptor

/**
 * Closes the answer of a failed request. The Jellyfin SDK throws on an error status without closing it, and its
 * connection then stays in use until the garbage collector finds it.
 */
internal val closeErrorAnswers = Interceptor { chain ->
    val response = chain.proceed(chain.request())
    if (!response.isSuccessful) response.close()
    response
}
