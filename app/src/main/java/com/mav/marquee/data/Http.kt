package com.mav.marquee.data

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Shared JSON config: tolerant of server-side additions, compact on disk. */
val MarqueeJson = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
    explicitNulls = false
    encodeDefaults = false
}

class HttpException(val code: Int, message: String) : IOException(message)

internal val JSON_MEDIA = "application/json".toMediaType()
internal val EMPTY_BODY: RequestBody = ByteArray(0).toRequestBody(null)

/** Await an OkHttp call without blocking a thread; cancels the call on coroutine cancellation. */
internal suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { runCatching { cancel() } }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
        override fun onResponse(call: Call, response: Response) { cont.resume(response) }
    })
}

/**
 * Await the whole answer. [read] runs on OkHttp's worker thread and the response is closed after it, so
 * cancelling the coroutine aborts the request at any point, including halfway through the body.
 */
internal suspend fun <T> Call.awaitRead(read: (Response) -> T): T = suspendCancellableCoroutine { cont ->
    cont.invokeOnCancellation { runCatching { cancel() } }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
        override fun onResponse(call: Call, response: Response) {
            val result = runCatching { response.use(read) }
            if (cont.isActive) cont.resumeWith(result)
        }
    })
}

/**
 * The server could not be reached, or a proxy in front of it says it is not up yet (502-504, which
 * Jellyfin itself also answers while starting). Worth another try, unlike a refused request.
 */
internal fun Throwable.isConnectivityFailure(): Boolean =
    this is IOException && (this !is HttpException || isServerAway(code))

/** Answers that come from a proxy without its server, or from a server that is still starting. */
internal fun isServerAway(code: Int): Boolean = code in 502..504

/** Unambiguous: no connection could be opened. A slow answer does not count. */
internal fun Throwable.isUnreachable(): Boolean = generateSequence(this) { it.cause }.take(8).any {
    it is ConnectException || it is NoRouteToHostException || it is UnknownHostException ||
        it is SocketTimeoutException && it.message.orEmpty().contains("connect", ignoreCase = true)
}

internal fun url(base: String, path: String, build: HttpUrl.Builder.() -> Unit = {}): HttpUrl =
    "$base$path".toHttpUrl().newBuilder().apply(build).build()

internal fun HttpUrl.Builder.q(name: String, value: Any?): HttpUrl.Builder {
    if (value != null) addQueryParameter(name, value.toString())
    return this
}

internal fun HttpUrl.Builder.q(name: String, values: Collection<String>?): HttpUrl.Builder {
    if (!values.isNullOrEmpty()) addQueryParameter(name, values.joinToString(","))
    return this
}

internal fun get(u: HttpUrl): Request = Request.Builder().url(u).get().build()
internal fun post(u: HttpUrl, body: RequestBody = EMPTY_BODY): Request = Request.Builder().url(u).post(body).build()
internal fun delete(u: HttpUrl): Request = Request.Builder().url(u).delete().build()
