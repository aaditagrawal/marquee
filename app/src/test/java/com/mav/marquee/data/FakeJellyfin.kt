// SPDX-License-Identifier: GPL-3.0-or-later
package com.mav.marquee.data

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.CopyOnWriteArrayList

/** Local server answering the address-change and sign-in calls at any base path. All values are synthetic. */
internal class FakeJellyfin(private val id: String, private val acceptsToken: Boolean = true) : AutoCloseable {
    private val server = MockWebServer()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    /** Overrides the normal answer for a path. */
    @Volatile var answer: (String) -> MockResponse? = { null }
    val url: String

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val path = request.requestUrl!!.encodedPath
                return answer(path) ?: when {
                    path.endsWith("/System/Info/Public") -> json("""{"ServerName":"Synthetic","Version":"10.11.0","Id":"$id"}""")
                    path.endsWith("/Users/Me") -> if (acceptsToken && request.carries(TOKEN)) json("""{"Id":"$USER","Name":"Demo","ServerId":"$id"}""")
                        else MockResponse().setResponseCode(401)
                    path.endsWith("/Users/Public") -> json("""[{"Id":"$USER","Name":"Demo"}]""")
                    path.endsWith("/QuickConnect/Enabled") -> json("true")
                    path.endsWith("/Users/AuthenticateByName") -> json("""{"User":{"Id":"new-user","Name":"New"},"AccessToken":"$NEW_TOKEN"}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }
        server.start()
        url = server.url("/").toString().trimEnd('/')
    }

    fun paths(): List<String> = requests.map { it.requestUrl!!.encodedPath }
    /** Requests carrying the signed-in session's token anywhere: headers, URL or body. */
    fun withToken(): List<String> = requests.filter { it.carries(TOKEN) }.map { it.requestUrl!!.encodedPath }
    override fun close() = server.shutdown()

    companion object {
        const val TOKEN = "synthetic-token"
        const val NEW_TOKEN = "synthetic-new-session"
        const val USER = "0123456789abcdef0123456789abcdef"
        const val HOME_ID = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
        const val OTHER_ID = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
        private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)
        // Not headers.toString(), which redacts Authorization.
        private fun RecordedRequest.carries(secret: String) =
            headers.any { (_, value) -> secret in value } || secret in requestLine || secret in body.clone().readUtf8()
    }
}
