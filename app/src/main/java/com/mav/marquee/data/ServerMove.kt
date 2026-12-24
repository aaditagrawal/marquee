// SPDX-License-Identifier: GPL-3.0-or-later
package com.mav.marquee.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.Request

/**
 * Changes the server address of a signed-in session without signing out.
 *
 * The token is sent to the new address only after that address has reported the same public server Id
 * (`/System/Info/Public`, unauthenticated) as the current server. If the Id differs, or the current server's
 * Id was never learned and its old address no longer answers, the result is [Result.SignIn] and the token
 * stays put. With a matching Id the token is checked against the new address before anything is saved.
 * Every outcome except [Result.Moved] leaves [Session] as it was.
 */
internal object ServerMove {
    sealed interface Result {
        data object Moved : Result
        /** The address typed is the one in use. */
        data object Unchanged : Result
        /** [base] is a Jellyfin server, but the user has to sign in there; [reason] says why. */
        data class SignIn(val base: String, val info: PublicSystemInfo, val reason: String) : Result
    }

    const val DIFFERENT = "This is a different Jellyfin server, so your saved sign-in wasn't sent to it. Sign in to switch."
    const val UNKNOWN = "Your old address isn't answering, so Marquee can't tell if this is the same server. Sign in to switch."
    const val REJECTED = "This server no longer accepts your saved sign-in. Sign in again to switch."
    const val DOWNGRADE = "This address only answered without encryption. To use it anyway, type http:// in front of it."

    /** Throws [ServerAddress.Invalid] or [ServerProbe.Failure], both with a message for the user. */
    suspend fun move(
        input: String,
        fetch: suspend (String) -> PublicSystemInfo = { ServerProbe.fetchPublicInfo(it, ServerProbe.strictClient) },
    ): Result = coroutineScope {
        val current = Session.serverUrl
        val token = Session.accessToken
        val userId = Session.userId
        // Alongside the new address, because an old one that is gone takes seconds to time out.
        val learning = async {
            if (Session.serverId.isEmpty()) try { Session.learnServerId(current, fetch(current).id) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { }
        }
        val (base, info) = ServerProbe.resolve(input, fetch)
        if (current.startsWith("https://") && base.startsWith("http://") && !ServerAddress.hasScheme(input))
            throw ServerProbe.Failure(DOWNGRADE)
        learning.await()
        val known = Session.serverId
        val found = info.id.orEmpty()
        when {
            base == current && (known.isEmpty() || sameId(known, found)) -> Result.Unchanged
            known.isEmpty() -> Result.SignIn(base, info, UNKNOWN)
            !sameId(known, found) -> Result.SignIn(base, info, DIFFERENT)
            !accepts(base, token, userId) -> Result.SignIn(base, info, REJECTED)
            else -> {
                Session.moveServer(base, found)
                ServerStatus.reset()
                Result.Moved
            }
        }
    }

    /** Whether [base], already shown to be the same server, still knows this token and user. */
    private suspend fun accepts(base: String, token: String, userId: String): Boolean = try {
        withContext(Dispatchers.IO) {
            val request = Request.Builder().url(url(base, "/Users/Me")).header("Authorization", Session.authorizationHeader(token)).build()
            ServerProbe.strictClient.newCall(request).await().use { r ->
                when {
                    r.isSuccessful -> sameId(MarqueeJson.decodeFromString(UserDto.serializer(), r.body!!.string()).id, userId)
                    r.code == 401 || r.code == 403 -> false
                    else -> throw HttpException(r.code, "HTTP ${r.code} /Users/Me")
                }
            }
        }
    } catch (e: CancellationException) { throw e }
    catch (e: Exception) { throw ServerProbe.Failure(ServerProbe.message(e, explicitScheme = true)) }

    /** Jellyfin writes the same id with or without dashes depending on the endpoint. */
    private fun sameId(a: String, b: String): Boolean =
        a.isNotBlank() && a.replace("-", "").equals(b.replace("-", ""), ignoreCase = true)
}
