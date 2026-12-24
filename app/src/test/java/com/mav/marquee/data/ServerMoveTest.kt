// SPDX-License-Identifier: GPL-3.0-or-later
package com.mav.marquee.data

import com.mav.marquee.data.FakeJellyfin.Companion.HOME_ID
import com.mav.marquee.data.FakeJellyfin.Companion.NEW_TOKEN
import com.mav.marquee.data.FakeJellyfin.Companion.OTHER_ID
import com.mav.marquee.data.FakeJellyfin.Companion.TOKEN
import com.mav.marquee.data.FakeJellyfin.Companion.USER
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.net.ConnectException

/** Changing the server address: the token only reaches an address that proved to be the same server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = android.app.Application::class)
class ServerMoveTest {
    private val servers = mutableListOf<FakeJellyfin>()
    private fun jellyfin(id: String, acceptsToken: Boolean = true) = FakeJellyfin(id, acceptsToken).also { servers += it }
    /** An address nothing listens on any more. */
    private fun deadUrl(): String = FakeJellyfin(HOME_ID).run { close(); url }

    @Before fun setup() = reloadSession()

    @After fun cleanup() {
        Session.logout(); Session.setServer(""); ServerStatus.reset()
        servers.forEach { it.close() }
    }

    /** What the next app start reads from storage. */
    private fun reloadSession() {
        Session::class.java.getDeclaredField("prefs").apply { isAccessible = true }.set(null, null)
        Session.init(RuntimeEnvironment.getApplication())
    }

    private fun signedInAt(url: String, id: String? = HOME_ID) = Session.login(url, TOKEN, USER, "Demo", id)
    private fun move(address: String) = runBlocking { ServerMove.move(address) }
    private fun assertSession(url: String, id: String) {
        assertEquals(url, Session.serverUrl); assertEquals(id, Session.serverId)
        assertEquals(TOKEN, Session.accessToken); assertEquals(USER, Session.userId); assertEquals("Demo", Session.userName)
    }

    @Test fun sameIdSwitchesAndKeepsTheSession() {
        val moved = jellyfin(HOME_ID)
        signedInAt(deadUrl()); ServerStatus.unreachable()
        assertEquals(ServerMove.Result.Moved, move(moved.url))
        assertSession(moved.url, HOME_ID)
        assertFalse(ServerStatus.isDown)
        assertEquals(listOf("/System/Info/Public", "/Users/Me"), moved.paths())
        assertEquals("only after the Id matched", listOf("/Users/Me"), moved.withToken())
        reloadSession()
        assertSession(moved.url, HOME_ID)
    }

    @Test fun differentIdNeverReceivesTheToken() {
        val old = deadUrl(); val other = jellyfin(OTHER_ID)
        signedInAt(old)
        val result = move(other.url) as ServerMove.Result.SignIn
        assertEquals(ServerMove.DIFFERENT, result.reason); assertEquals(other.url, result.base)
        assertEquals(listOf("/System/Info/Public"), other.paths())
        assertEquals(emptyList<String>(), other.withToken())
        assertSession(old, HOME_ID)
    }

    @Test fun differentServerUnderTheCurrentAddressGetsNoToken() {
        // The interceptor would attach the token here: the new base path is inside the current address.
        val host = jellyfin(OTHER_ID)
        signedInAt(host.url)
        assertTrue(move("${host.url}/other") is ServerMove.Result.SignIn)
        assertEquals(emptyList<String>(), host.withToken())
        assertSession(host.url, HOME_ID)
    }

    @Test fun unknownIdWithTheOldAddressGoneRequiresSignIn() {
        val old = deadUrl(); val server = jellyfin(HOME_ID)
        signedInAt(old, id = null)
        assertEquals(ServerMove.UNKNOWN, (move(server.url) as ServerMove.Result.SignIn).reason)
        assertEquals(emptyList<String>(), server.withToken())
        assertSession(old, "")
    }

    @Test fun unknownIdIsLearnedWhileTheOldAddressAnswers() {
        val old = jellyfin(HOME_ID); val moved = jellyfin(HOME_ID)
        signedInAt(old.url, id = null)
        assertEquals(ServerMove.Result.Moved, move(moved.url))
        assertSession(moved.url, HOME_ID)
    }

    @Test fun rejectedTokenRequiresSignIn() {
        val old = deadUrl(); val server = jellyfin(HOME_ID, acceptsToken = false)
        signedInAt(old)
        assertEquals(ServerMove.REJECTED, (move(server.url) as ServerMove.Result.SignIn).reason)
        assertSession(old, HOME_ID)
    }

    @Test fun failuresKeepTheOldAddress() {
        val old = deadUrl(); val broken = jellyfin(HOME_ID)
        signedInAt(old)
        assertThrows(ServerProbe.Failure::class.java) { move(deadUrl()) }
        assertThrows(ServerAddress.Invalid::class.java) { move("http://user:pw@host") }
        broken.answer = { path -> if (path.endsWith("/Users/Me")) MockResponse().setResponseCode(500) else null }
        assertThrows(ServerProbe.Failure::class.java) { move(broken.url) }
        assertSession(old, HOME_ID)
        reloadSession()
        assertSession(old, HOME_ID)
    }

    @Test fun redirectDoesNotVouchForAnAddress() {
        // Following it would show the right Id for an address that is not that server.
        val old = deadUrl(); val real = jellyfin(HOME_ID); val redirecting = jellyfin(OTHER_ID)
        redirecting.answer = { path -> MockResponse().setResponseCode(302).setHeader("Location", real.url + path) }
        signedInAt(old)
        assertThrows(ServerProbe.Failure::class.java) { move(redirecting.url) }
        assertEquals(emptyList<String>(), redirecting.withToken() + real.withToken())
        assertSession(old, HOME_ID)
    }

    @Test fun httpsIsOnlyLeftWhenHttpIsTyped() {
        signedInAt("https://media.example.com")
        val failure = assertThrows(ServerProbe.Failure::class.java) {
            runBlocking {
                ServerMove.move("jellyfin.example:8096") { base ->
                    if (base.startsWith("https://")) throw ConnectException("refused")
                    PublicSystemInfo(serverName = "Synthetic", id = HOME_ID)
                }
            }
        }
        assertEquals(ServerMove.DOWNGRADE, failure.message)
        assertSession("https://media.example.com", HOME_ID)
        val http = jellyfin(HOME_ID)
        assertEquals(ServerMove.Result.Moved, move(http.url))
        assertSession(http.url, HOME_ID)
    }

    @Test fun currentAddressIsUnchanged() {
        val server = jellyfin(HOME_ID)
        signedInAt(server.url)
        assertEquals(ServerMove.Result.Unchanged, move("${server.url}/web/#/home"))
        assertSession(server.url, HOME_ID)
    }

    @Test fun homesUserRequestTeachesTheIdOnce() {
        val server = jellyfin(HOME_ID)
        fun fetch(path: String) = Session.httpClient.newCall(Request.Builder().url(server.url + path).build()).execute().use { it.body!!.string() }
        signedInAt(server.url, id = null)
        fetch("/System/Info/Public")
        assertEquals("", Session.serverId)
        assertTrue("body is still readable", fetch("/Users/Me").contains(USER))
        assertEquals(HOME_ID, Session.serverId)
        reloadSession()
        assertEquals(HOME_ID, Session.serverId)
        signedInAt(server.url, id = OTHER_ID)
        fetch("/Users/Me")
        assertEquals("a known Id is never replaced", OTHER_ID, Session.serverId)
    }

    @Test fun signInElsewhereKeepsTheOldSessionUntilItSucceeds() {
        val old = deadUrl(); val other = jellyfin(OTHER_ID)
        signedInAt(old)
        val signIn = ServerSignIn(other.url, OTHER_ID)
        other.answer = { path -> if (path.endsWith("/AuthenticateByName")) MockResponse().setResponseCode(401) else null }
        runBlocking { assertEquals(1, signIn.publicUsers().size); assertTrue(signIn.quickConnectEnabled()) }
        assertThrows(HttpException::class.java) { runBlocking { signIn.authenticateByName("demo", "wrong") } }
        assertSession(old, HOME_ID)
        other.answer = { null }
        runBlocking { signIn.authenticateByName("demo", "synthetic") }
        assertEquals(emptyList<String>(), other.withToken())
        assertEquals(listOf(other.url, OTHER_ID, NEW_TOKEN, "new-user"),
            listOf(Session.serverUrl, Session.serverId, Session.accessToken, Session.userId))
    }

    @Test fun signInAfterAnAddressChangeDoesNotFollowRedirects() {
        val elsewhere = jellyfin(OTHER_ID); val redirecting = jellyfin(OTHER_ID)
        redirecting.answer = { path -> MockResponse().setResponseCode(307).setHeader("Location", elsewhere.url + path) }
        assertThrows(HttpException::class.java) {
            runBlocking { ServerSignIn(redirecting.url, OTHER_ID, followRedirects = false).authenticateByName("name", "synthetic-password") }
        }
        assertEquals(emptyList<String>(), elsewhere.paths())
    }

    @Test fun picturesOfAnotherServerUnderTheCurrentAddressAreNotRequested() {
        signedInAt("http://home.example")
        val user = UserDto(id = "user", name = "Demo", primaryImageTag = "tag")
        assertNull(com.mav.marquee.ui.login.avatar("http://home.example/other", user))
        assertTrue(com.mav.marquee.ui.login.avatar("http://new.example", user)!!.startsWith("http://new.example/Users/user/"))
    }

    @Test fun settingAnotherServerDropsTheToken() {
        signedInAt("http://old.example:8096")
        Session.setServer("http://new.example:8096")
        assertFalse(Session.isLoggedIn)
        assertEquals("", Session.accessToken); assertEquals("", Session.serverId)
    }
}
