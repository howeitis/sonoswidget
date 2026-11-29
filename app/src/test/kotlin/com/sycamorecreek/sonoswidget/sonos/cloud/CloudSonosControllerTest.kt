package com.sycamorecreek.sonoswidget.sonos.cloud

import com.sycamorecreek.sonoswidget.widget.ConnectionMode
import com.sycamorecreek.sonoswidget.widget.PlaybackState
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

class CloudSonosControllerTest {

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
    fun `cloud poll populates capabilities, mute, string imageUrl, and switches rooms by player id`() = runBlocking {
        val paths = CopyOnWriteArrayList<String>()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                paths += path
                return when (path) {
                    "/households" -> jsonResponse("""{"households":[{"id":"hh-1"}]}""")
                    "/households/hh-1/groups" -> jsonResponse(
                        """{
                            "groups": [
                                {"id":"group-kitchen","name":"Kitchen","coordinatorId":"RINCON_KITCHEN","playerIds":["RINCON_KITCHEN"]},
                                {"id":"group-office","name":"Office","coordinatorId":"RINCON_OFFICE","playerIds":["RINCON_OFFICE","RINCON_OFFICE_SUB"]}
                            ],
                            "players": [
                                {"id":"RINCON_KITCHEN","name":"Kitchen"},
                                {"id":"RINCON_OFFICE","name":"Office"},
                                {"id":"RINCON_OFFICE_SUB","name":"Office 2"}
                            ]
                        }"""
                    )
                    "/groups/group-kitchen/playback" -> jsonResponse(
                        """{"playbackState":"PLAYBACK_STATE_PLAYING","positionMillis":45000,"playModes":{"shuffle":true,"repeat":false,"repeatOne":false}}"""
                    )
                    "/groups/group-kitchen/playbackMetadata" -> jsonResponse(
                        """{"currentItem":{"track":{"name":"Morning Light","artist":{"name":"The Band"},"album":{"name":"Dawn"},"imageUrl":"https://img.example/cover.jpg","durationMillis":180000}}}"""
                    )
                    "/groups/group-kitchen/groupVolume" -> jsonResponse(
                        """{"volume":42,"muted":true}"""
                    )
                    "/groups/group-office/playback" -> jsonResponse(
                        """{"playbackState":"PLAYBACK_STATE_PAUSED","positionMillis":10000,"playModes":{"shuffle":false,"repeat":true,"repeatOne":false}}"""
                    )
                    "/groups/group-office/playbackMetadata" -> jsonResponse(
                        """{"currentItem":{"track":{"name":"Focus Track","artist":{"name":"Ambient"},"album":{"name":"Work"},"imageUrl":{"url":"https://img.example/office.jpg"},"durationMillis":240000}}}"""
                    )
                    "/groups/group-office/groupVolume" -> jsonResponse(
                        """{"volume":28,"muted":false}"""
                    )
                    "/groups/group-office/playback/play" -> jsonResponse("""{}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val storage = FakeTokenStorage(accessToken = "valid-token", refreshToken = "refresh-1", expired = false)
        val oauth = SonosOAuthManager(storage, tokenUrl = server.url("/token").toString())
        val api = SonosCloudApi(baseUrl = server.url("").toString().trimEnd('/'))
        val controller = CloudSonosController(oauth, api)

        val initial = controller.getPlaybackStatus()
        assertNotNull(initial)
        initial!!
        assertEquals(ConnectionMode.CLOUD, initial.connectionMode)
        assertEquals(PlaybackState.PLAYING, initial.playbackState)
        assertEquals("RINCON_KITCHEN", initial.activeZone.id)
        assertEquals("https://img.example/cover.jpg", initial.currentTrack.artUrl)
        assertEquals(42, initial.volume)
        assertTrue(initial.volumeMuted)
        assertTrue(initial.capabilities.canPlayPause)
        assertTrue(initial.capabilities.canNext)
        assertTrue(initial.capabilities.canPrevious)
        assertTrue(initial.capabilities.canChangeVolume)
        assertTrue(initial.capabilities.canShuffle)
        assertTrue(initial.capabilities.canRepeat)
        assertFalse(initial.capabilities.canGroup)
        assertFalse(initial.capabilities.canViewQueue)
        assertFalse(initial.capabilities.canPlayFavorites)
        assertFalse(initial.capabilities.canSeek)
        assertFalse(initial.capabilities.canMute)

        // Switching by player ID (Zone.id, including a non-coordinator member) resolves its parent group.
        controller.setActiveGroup("RINCON_OFFICE_SUB")
        assertTrue(controller.play())
        assertTrue(paths.contains("/groups/group-office/playback/play"))

        val switched = controller.getPlaybackStatus()
        assertNotNull(switched)
        switched!!
        assertEquals("RINCON_OFFICE", switched.activeZone.id)
        assertEquals("Focus Track", switched.currentTrack.name)
        assertEquals("https://img.example/office.jpg", switched.currentTrack.artUrl)
        assertEquals(28, switched.volume)
        assertFalse(switched.volumeMuted)
    }

    @Test
    fun `http 401 refreshes token once and retries cloud command`() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                val auth = request.getHeader("Authorization")
                return when {
                    path == "/token" -> jsonResponse(
                        """{"access_token":"refreshed-token","refresh_token":"refresh-2","expires_in":3600}"""
                    )
                    path == "/households" -> jsonResponse("""{"households":[{"id":"hh-1"}]}""")
                    path == "/households/hh-1/groups" -> jsonResponse(
                        """{"groups":[{"id":"group-1","name":"Living Room","coordinatorId":"p1","playerIds":["p1"]}],"players":[{"id":"p1","name":"Living Room"}]}"""
                    )
                    path == "/groups/group-1/playback/play" && auth == "Bearer stale-token" ->
                        MockResponse().setResponseCode(401)
                    path == "/groups/group-1/playback/play" && auth == "Bearer refreshed-token" ->
                        jsonResponse("""{}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val storage = FakeTokenStorage(accessToken = "stale-token", refreshToken = "refresh-1", expired = false)
        val oauth = SonosOAuthManager(storage, tokenUrl = server.url("/token").toString())
        val api = SonosCloudApi(baseUrl = server.url("").toString().trimEnd('/'))
        val controller = CloudSonosController(oauth, api)

        assertTrue(controller.play())
        assertEquals("refreshed-token", storage.accessToken)
    }

    @Test
    fun `consecutive cloud polls reuse cached groups within throttle window`() = runBlocking {
        var groupCalls = 0
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                return when (request.path.orEmpty()) {
                    "/households" -> jsonResponse("""{"households":[{"id":"hh-1"}]}""")
                    "/households/hh-1/groups" -> {
                        groupCalls++
                        jsonResponse(
                            """{"groups":[{"id":"group-1","name":"Living Room","coordinatorId":"p1","playerIds":["p1"]}],"players":[{"id":"p1","name":"Living Room"}]}"""
                        )
                    }
                    "/groups/group-1/playback" -> jsonResponse(
                        """{"playbackState":"PLAYBACK_STATE_PLAYING","positionMillis":5000,"playModes":{"shuffle":false,"repeat":false,"repeatOne":false}}"""
                    )
                    "/groups/group-1/playbackMetadata" -> jsonResponse(
                        """{"currentItem":{"track":{"name":"Track","artist":{"name":"Artist"},"album":{"name":"Album"},"durationMillis":120000}}}"""
                    )
                    "/groups/group-1/groupVolume" -> jsonResponse("""{"volume":35,"muted":false}""")
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val storage = FakeTokenStorage(accessToken = "valid-token", refreshToken = "refresh-1", expired = false)
        val oauth = SonosOAuthManager(storage, tokenUrl = server.url("/token").toString())
        val api = SonosCloudApi(baseUrl = server.url("").toString().trimEnd('/'))
        val controller = CloudSonosController(oauth, api)

        assertNotNull(controller.getPlaybackStatus())
        assertNotNull(controller.getPlaybackStatus())
        assertNotNull(controller.getPlaybackStatus())
        assertEquals(1, groupCalls)
    }

    private fun jsonResponse(body: String): MockResponse =
        MockResponse().setResponseCode(200).setBody(body)
}
