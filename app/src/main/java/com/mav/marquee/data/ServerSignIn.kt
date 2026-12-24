// SPDX-License-Identifier: GPL-3.0-or-later
package com.mav.marquee.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Sign-in calls for one server, which need not be the one [Session] uses yet: a current session stays as it is,
 * and its token is never sent here, until [Session.login] stores the new one.
 */
internal class ServerSignIn(
    val base: String,
    private val serverId: String?,
    /** False when changing the address: a redirect could carry the password to a server nobody checked. */
    private val followRedirects: Boolean = true,
) {
    private val client by lazy {
        shared.newBuilder().followRedirects(followRedirects).followSslRedirects(followRedirects).build()
    }

    /** Users visible on the login screen (may be empty if the server hides them). */
    suspend fun publicUsers(): List<UserDto> = call(request("/Users/Public"), ListSerializer(UserDto.serializer()))

    suspend fun quickConnectEnabled(): Boolean = try {
        text(request("/QuickConnect/Enabled")).trim() == "true"
    } catch (e: CancellationException) { throw e } catch (_: Exception) { false }

    /** Show [QuickConnectState.code] to the user, keep [QuickConnectState.secret] private. */
    suspend fun quickConnectInitiate(): QuickConnectState = call(request("/QuickConnect/Initiate", EMPTY_BODY), QuickConnectState.serializer())

    suspend fun quickConnectState(secret: String): QuickConnectState =
        call(get(url(base, "/QuickConnect/Connect") { q("secret", secret) }), QuickConnectState.serializer())

    /** Exchanges an approved Quick Connect secret for a token; persists the session. */
    suspend fun quickConnectAuthenticate(secret: String) =
        signIn("/Users/AuthenticateWithQuickConnect", buildJsonObject { put("Secret", secret) }.toString())

    /** Password sign-in; persists the session, never the password. */
    suspend fun authenticateByName(username: String, password: String) =
        signIn("/Users/AuthenticateByName", buildJsonObject { put("Username", username); put("Pw", password) }.toString())

    private suspend fun signIn(path: String, body: String) {
        val result = call(request(path, body.toRequestBody(JSON_MEDIA)), AuthResult.serializer())
        Session.login(base, result.accessToken, result.user.id, result.user.name, serverId)
        ServerStatus.reset()
    }

    private fun request(path: String, body: RequestBody? = null): Request =
        if (body == null) get(url(base, path)) else post(url(base, path), body)

    private suspend fun <T> call(request: Request, serializer: KSerializer<T>): T {
        val body = text(request)
        return withContext(Dispatchers.Default) { MarqueeJson.decodeFromString(serializer, body) }
    }

    private suspend fun text(request: Request): String = withContext(Dispatchers.IO) {
        val anonymous = request.newBuilder().header("Authorization", Session.authorizationHeader(token = "")).build()
        client.newCall(anonymous).await().use { r ->
            if (!r.isSuccessful) throw HttpException(r.code, "HTTP ${r.code} ${request.url.encodedPath}")
            r.body!!.string()
        }
    }

    private companion object {
        val shared by lazy { Session.httpClient.newBuilder().apply { interceptors().clear() }.callTimeout(30, TimeUnit.SECONDS).build() }
    }
}
