package com.sycamorecreek.sonoswidget.sonos.cloud

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit

class SonosOAuthManagerTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `concurrent ensureValidToken calls coalesce onto a single refresh request`() = runBlocking {
        val storage = FakeTokenStorage(
            accessToken = "expired-access",
            refreshToken = "refresh-1",
            expired = true
        )
        // Delay response slightly so all callers overlap while the refresh is in flight.
        server.enqueue(
            MockResponse()
                .setBodyDelay(150, TimeUnit.MILLISECONDS)
                .setResponseCode(200)
                .setBody("""{"access_token":"fresh-access","refresh_token":"refresh-2","expires_in":3600}""")
        )
        val manager = SonosOAuthManager(storage, tokenUrl = server.url("/token").toString())

        val results = (1..5).map {
            async { manager.ensureValidToken() }
        }.awaitAll()

        assertEquals(List(5) { "fresh-access" }, results)
        assertEquals(1, server.requestCount)
        assertEquals("refresh-2", storage.refreshToken)
    }

    @Test
    fun `concurrent forceRefreshToken calls after 401 issue only one refresh`() = runBlocking {
        val storage = FakeTokenStorage(
            accessToken = "stale-access",
            refreshToken = "refresh-1",
            expired = false
        )
        server.enqueue(
            MockResponse()
                .setBodyDelay(100, TimeUnit.MILLISECONDS)
                .setResponseCode(200)
                .setBody("""{"access_token":"rotated-access","refresh_token":"refresh-2","expires_in":3600}""")
        )
        val manager = SonosOAuthManager(storage, tokenUrl = server.url("/token").toString())

        val results = (1..4).map {
            async { manager.forceRefreshToken("stale-access") }
        }.awaitAll()

        assertEquals(List(4) { "rotated-access" }, results)
        assertEquals(1, server.requestCount)
    }

    @Test
    fun `401 on refresh clears stored tokens`() = runBlocking {
        val storage = FakeTokenStorage(
            accessToken = "expired-access",
            refreshToken = "revoked-refresh",
            expired = true
        )
        server.enqueue(MockResponse().setResponseCode(401).setBody("""{"error":"invalid_grant"}"""))
        val manager = SonosOAuthManager(storage, tokenUrl = server.url("/token").toString())

        assertNull(manager.ensureValidToken())
        assertFalse(storage.isLoggedIn)
        assertNull(storage.accessToken)
        assertNull(storage.refreshToken)
    }
}

internal class FakeTokenStorage(
    override var accessToken: String? = null,
    override var refreshToken: String? = null,
    private var expired: Boolean = false
) : OAuthTokenStorage {

    override val isLoggedIn: Boolean get() = refreshToken != null
    override val isAccessTokenExpired: Boolean get() = expired
    override var pendingOAuthState: String? = null

    override fun saveTokens(accessToken: String, refreshToken: String, expiresInSeconds: Long) {
        this.accessToken = accessToken
        this.refreshToken = refreshToken
        this.expired = expiresInSeconds <= 0
    }

    override fun updateAccessToken(accessToken: String, expiresInSeconds: Long, newRefreshToken: String?) {
        this.accessToken = accessToken
        if (newRefreshToken != null) this.refreshToken = newRefreshToken
        this.expired = expiresInSeconds <= 0
    }

    override fun clearTokens() {
        accessToken = null
        refreshToken = null
        expired = true
    }
}
