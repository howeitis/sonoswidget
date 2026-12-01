package com.sycamorecreek.sonoswidget.data

import com.sycamorecreek.sonoswidget.sonos.local.CommandTransportOutcome
import com.sycamorecreek.sonoswidget.sonos.local.DiscoveredSpeaker
import com.sycamorecreek.sonoswidget.sonos.local.FavoriteInfo
import com.sycamorecreek.sonoswidget.sonos.local.MediaInfo
import com.sycamorecreek.sonoswidget.sonos.local.MuteInfo
import com.sycamorecreek.sonoswidget.sonos.local.PositionInfo
import com.sycamorecreek.sonoswidget.sonos.local.QueueItemInfo
import com.sycamorecreek.sonoswidget.sonos.local.TrackMetadata
import com.sycamorecreek.sonoswidget.sonos.local.TransportInfo
import com.sycamorecreek.sonoswidget.sonos.local.TransportSettings
import com.sycamorecreek.sonoswidget.sonos.local.VolumeInfo
import com.sycamorecreek.sonoswidget.sonos.local.ZoneGroup
import com.sycamorecreek.sonoswidget.sonos.local.ZoneGroupMember
import com.sycamorecreek.sonoswidget.widget.ConnectionMode
import com.sycamorecreek.sonoswidget.widget.PlaybackState
import com.sycamorecreek.sonoswidget.widget.RepeatMode
import com.sycamorecreek.sonoswidget.widget.SonosWidgetState
import com.sycamorecreek.sonoswidget.widget.Track
import com.sycamorecreek.sonoswidget.widget.WidgetColorPalette
import com.sycamorecreek.sonoswidget.widget.WidgetOperationPhase
import com.sycamorecreek.sonoswidget.widget.WidgetOperationType
import com.sycamorecreek.sonoswidget.widget.Zone
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * End-to-end JVM orchestration tests driving the real [SonosRepository] and its
 * extracted coordinators ([SonosDiscoveryEngine], [SonosPollCoordinator],
 * [ArtworkPipeline], [GroupingCoordinator]) through pure transport seams.
 */
class SonosRepositoryOrchestrationTest {

    private class FakeEnvironment(
        var onWifi: Boolean = true,
        var now: Long = 1_000_000L
    ) : RepositoryEnvironment {
        var wifiReconnectScheduledCount = 0
        override fun isOnWifi(): Boolean = onWifi
        override fun scheduleWifiReconnect() {
            wifiReconnectScheduledCount++
        }
        override fun nowMs(): Long = now
        override fun elapsedRealtimeMs(): Long = now
    }

    private class FakePreferencesStore(
        saved: SonosPreferences.ActiveSpeaker? = null,
        var roomFollow: SonosPreferences.RoomFollowPreferences = SonosPreferences.RoomFollowPreferences(
            version = RoomFollowMigrationPolicy.CURRENT_VERSION,
            mode = SonosPreferences.RoomFollowMode.STAY_WITH_ROOM,
            target = null
        ),
        var manualIps: Set<String> = emptySet(),
        var quickPlayPicks: List<QuickPlayPolicy.Pick?> = List(QuickPlayPolicy.SLOT_COUNT) { null }
    ) : SonosPreferencesStore {
        private val savedFlow = MutableStateFlow(saved)
        override val activeSpeaker: Flow<SonosPreferences.ActiveSpeaker?> = savedFlow
        override suspend fun saveActiveSpeaker(zoneId: String, zoneName: String, ip: String, port: Int) {
            savedFlow.value = SonosPreferences.ActiveSpeaker(zoneId, zoneName, ip, port)
        }
        override suspend fun getManualIps(): Set<String> = manualIps
        override suspend fun migrateExperiencePreferences(hasPersistedWidgetState: Boolean) = roomFollow
        override suspend fun getRoomFollowPreferences() = roomFollow
        override suspend fun getQuickPlayPicks() = quickPlayPicks
    }

    private class FakeArtworkStore : ArtworkStore {
        var loadCalls = 0
        var clearCalls = 0
        var paletteToReturn: WidgetColorPalette? = WidgetColorPalette(background = "#111122", accent = "#44AAFF")

        override suspend fun loadExtractAndRender(
            artUrl: String?,
            speakerIp: String?,
            artworkVersion: String,
            cachedPalette: WidgetColorPalette?,
            reuseCachedPalette: Boolean
        ): WidgetColorPalette? {
            loadCalls++
            return if (artUrl.isNullOrBlank()) null else paletteToReturn
        }

        override fun clearBackground() {
            clearCalls++
        }
    }

    private class FakeCloudTransport(
        override var isLoggedIn: Boolean = false,
        var playbackStatus: SonosWidgetState? = null
    ) : CloudSonosTransport {
        override var isRateLimited: Boolean = false
        override suspend fun getPlaybackStatus(): SonosWidgetState? = playbackStatus
        override suspend fun play(): Boolean = true
        override suspend fun pause(): Boolean = true
        override suspend fun next(): Boolean = true
        override suspend fun previous(): Boolean = true
        override suspend fun setVolume(volume: Int): Boolean = true
        override suspend fun setShuffle(enabled: Boolean): Boolean = true
        override suspend fun setRepeat(repeatMode: RepeatMode): Boolean = true
        override fun setActiveGroup(zoneOrGroupId: String) {}
        override fun clearCache() {}
    }

    private class FakeLocalTransport : LocalSonosTransport {
        var hasPermission = true
        var discovered: List<DiscoveredSpeaker> = emptyList()
        var topologyByIp: MutableMap<String, List<ZoneGroup>> = mutableMapOf()
        var transportByIp: MutableMap<String, TransportInfo?> = mutableMapOf()
        var positionByIp: MutableMap<String, PositionInfo?> = mutableMapOf()
        var volumeByIp: MutableMap<String, VolumeInfo?> = mutableMapOf()
        var favorites: List<FavoriteInfo> = emptyList()
        var queue: List<QueueItemInfo> = emptyList()
        var playOutcomeResult: CommandTransportOutcome = CommandTransportOutcome.ACKNOWLEDGED
        var playFavoriteResult: Boolean = true
        var addToGroupResults: MutableMap<String, Boolean> = mutableMapOf()
        var removeFromGroupResults: MutableMap<String, Boolean> = mutableMapOf()
        val addedMembers = CopyOnWriteArrayList<String>()
        val removedMembers = CopyOnWriteArrayList<String>()

        override fun hasLocalNetworkPermission(): Boolean = hasPermission
        override suspend fun discoverSpeakers(): List<DiscoveredSpeaker> = discovered
        override suspend fun playOutcome(ip: String, port: Int) = playOutcomeResult
        override suspend fun pauseOutcome(ip: String, port: Int) = CommandTransportOutcome.ACKNOWLEDGED
        override suspend fun nextOutcome(ip: String, port: Int) = CommandTransportOutcome.ACKNOWLEDGED
        override suspend fun previousOutcome(ip: String, port: Int) = CommandTransportOutcome.ACKNOWLEDGED
        override suspend fun seekOutcome(ip: String, port: Int, positionMs: Long) = CommandTransportOutcome.ACKNOWLEDGED
        override suspend fun setPlayMode(ip: String, port: Int, playMode: String) = true
        override suspend fun getTransportSettings(ip: String, port: Int) = TransportSettings("NORMAL")
        override suspend fun getTransportInfo(ip: String, port: Int): TransportInfo? = transportByIp[ip]
        override suspend fun getMediaInfo(ip: String, port: Int) = MediaInfo(nrTracks = queue.size, currentUri = "", metadata = null)
        override suspend fun setVolumeOutcome(ip: String, port: Int, volume: Int) = CommandTransportOutcome.ACKNOWLEDGED
        override suspend fun getMute(ip: String, port: Int) = MuteInfo(false)
        override suspend fun setMuteOutcome(ip: String, port: Int, muted: Boolean) = CommandTransportOutcome.ACKNOWLEDGED
        override suspend fun getGroupVolume(ip: String, port: Int) = volumeByIp[ip]
        override suspend fun setGroupVolumeOutcome(ip: String, port: Int, volume: Int) = CommandTransportOutcome.ACKNOWLEDGED
        override suspend fun getGroupMute(ip: String, port: Int) = MuteInfo(false)
        override suspend fun setGroupMuteOutcome(ip: String, port: Int, muted: Boolean) = CommandTransportOutcome.ACKNOWLEDGED
        override suspend fun getZoneGroupState(ip: String, port: Int): List<ZoneGroup>? = topologyByIp[ip]
        override suspend fun seekToTrack(ip: String, port: Int, trackNr: Int) = true
        override suspend fun browseQueue(ip: String, port: Int, startIndex: Int, count: Int) = queue
        override suspend fun browseFavorites(ip: String, port: Int, count: Int) = favorites
        override suspend fun playFavorite(
            ip: String,
            port: Int,
            uri: String,
            metadata: String,
            coordinatorUuid: String?
        ): Boolean = playFavoriteResult
        override suspend fun addToGroup(ip: String, port: Int, coordinatorUuid: String): Boolean {
            addedMembers += ip
            return addToGroupResults[ip] ?: true
        }
        override suspend fun removeFromGroup(ip: String, port: Int): Boolean {
            removedMembers += ip
            return removeFromGroupResults[ip] ?: true
        }
        override suspend fun pollPlaybackState(ip: String, port: Int): Triple<TransportInfo?, PositionInfo?, VolumeInfo?> =
            Triple(transportByIp[ip], positionByIp[ip], volumeByIp[ip])
    }

    private fun twoRoomTopology(): List<ZoneGroup> = listOf(
        ZoneGroup(
            coordinatorId = "RINCON_LIVING",
            groupId = "RINCON_LIVING:1",
            members = listOf(
                ZoneGroupMember("RINCON_LIVING", "Living Room", "192.168.1.10", 1400, isCoordinator = true)
            )
        ),
        ZoneGroup(
            coordinatorId = "RINCON_KITCHEN",
            groupId = "RINCON_KITCHEN:2",
            members = listOf(
                ZoneGroupMember("RINCON_KITCHEN", "Kitchen", "192.168.1.20", 1400, isCoordinator = true)
            )
        )
    )

    private fun buildRepo(
        local: FakeLocalTransport = FakeLocalTransport(),
        cloud: FakeCloudTransport = FakeCloudTransport(),
        prefs: FakePreferencesStore = FakePreferencesStore(),
        artwork: FakeArtworkStore = FakeArtworkStore(),
        env: FakeEnvironment = FakeEnvironment(),
        probe: SpeakerReachabilityProbe = SpeakerReachabilityProbe { _, _ -> true }
    ): SonosRepository = SonosRepository(
        local = local,
        cloud = cloud,
        preferences = prefs,
        artworkStore = artwork,
        reachabilityProbe = probe,
        environment = env,
        statePublisher = WidgetStatePublisher(SonosWidgetState()) {},
        onSignOutOAuth = {},
        groupingSettleDelayMs = 0L
    )

    @Test
    fun `discoverAndConnect rejects DHCP-swapped saved IP and falls through to local discovery`() = runBlocking {
        val local = FakeLocalTransport()
        val topology = twoRoomTopology()
        // Saved speaker was RINCON_OFFICE @ 192.168.1.10, but DHCP gave .10 to Living Room.
        local.transportByIp["192.168.1.10"] = TransportInfo("PLAYING", "OK", "1")
        local.topologyByIp["192.168.1.10"] = topology
        local.discovered = listOf(
            DiscoveredSpeaker(ip = "192.168.1.10", port = 1400, id = "RINCON_LIVING", displayName = "Living Room")
        )
        val prefs = FakePreferencesStore(
            saved = SonosPreferences.ActiveSpeaker("RINCON_OFFICE", "Office", "192.168.1.10", 1400)
        )
        val repo = buildRepo(local = local, prefs = prefs)

        // Step 0 alone must reject the DHCP-swapped room.
        assertFalse(repo.restoreFromPreferences())
        // Full discovery falls through to SSDP/mDNS and adopts the valid Living Room coordinator.
        assertTrue(repo.discoverAndConnect())
        assertEquals("192.168.1.10", repo.activeSpeakerIp)
        assertEquals(ConnectionMode.LOCAL_SSDP, repo.activeConnectionMode)
    }

    @Test
    fun `consecutive identical polls skip redundant artwork reloads and detect offline speakers after publish`() = runBlocking {
        val local = FakeLocalTransport()
        val topology = twoRoomTopology()
        local.discovered = listOf(DiscoveredSpeaker("192.168.1.10", 1400, "RINCON_LIVING", "Living Room"))
        local.topologyByIp["192.168.1.10"] = topology
        local.transportByIp["192.168.1.10"] = TransportInfo("PLAYING", "OK", "1")
        local.positionByIp["192.168.1.10"] = PositionInfo(
            trackNum = 1,
            trackDuration = "0:03:00",
            trackUri = "x-sonos-spotify:track",
            relTime = "0:00:20",
            metadata = TrackMetadata("Song A", "Artist A", "Album A", "/getaa?u=1", "0:03:00")
        )
        local.volumeByIp["192.168.1.10"] = VolumeInfo(40)
        local.favorites = listOf(FavoriteInfo("FV:2/1", "Morning", "x-rincon:1", "<DIDL-Lite/>", null))

        val artwork = FakeArtworkStore()
        // Kitchen (192.168.1.20) is powered off.
        val probe = SpeakerReachabilityProbe { ip, _ -> ip != "192.168.1.20" }
        val repo = buildRepo(local = local, artwork = artwork, probe = probe)

        assertTrue(repo.discoverAndConnect())
        val first = repo.pollAndUpdate()!!
        assertEquals("Song A", first.currentTrack.name)
        assertEquals(1, artwork.loadCalls)
        assertTrue("RINCON_KITCHEN" in first.offlineSpeakerIds)

        // Second poll with identical track/artwork skips ArtworkStore entirely.
        repo.pollAndUpdate()
        assertEquals(1, artwork.loadCalls)
    }

    @Test
    fun `switchZone, playFavorite, and applyGroupingDraft always retire pending operations on completion`() = runBlocking {
        val local = FakeLocalTransport()
        val topology = twoRoomTopology()
        local.discovered = listOf(DiscoveredSpeaker("192.168.1.10", 1400, "RINCON_LIVING", "Living Room"))
        for (ip in listOf("192.168.1.10", "192.168.1.20")) {
            local.topologyByIp[ip] = topology
            local.transportByIp[ip] = TransportInfo("PLAYING", "OK", "1")
            local.volumeByIp[ip] = VolumeInfo(35)
        }
        local.positionByIp["192.168.1.10"] = PositionInfo(1, "0:03:20", "uri1", "0:00:10", TrackMetadata("Living Track", "A", "B", null, "0:03:20"))
        local.positionByIp["192.168.1.20"] = PositionInfo(1, "0:03:20", "uri2", "0:00:10", TrackMetadata("Kitchen Track", "C", "D", null, "0:03:20"))
        local.favorites = listOf(FavoriteInfo("FV:2/1", "Jazz Mix", "x-rincon-cpcontainer:1", "<DIDL-Lite/>", null))

        val repo = buildRepo(local = local)
        assertTrue(repo.discoverAndConnect())
        repo.pollAndUpdate()

        // 1. Room switch retires SWITCHING_ROOM after destination poll.
        assertTrue(repo.switchZone("RINCON_KITCHEN"))
        assertEquals("RINCON_KITCHEN", repo.widgetState.value.activeZone.id)
        assertEquals("Kitchen Track", repo.widgetState.value.currentTrack.name)
        assertTrue(
            "SWITCHING_ROOM leaked after switchZone",
            repo.widgetState.value.pendingOperations.none { it.type == WidgetOperationType.SWITCHING_ROOM }
        )

        // 2. Favorite play retires LOADING_FAVORITE on both success and failure.
        assertTrue(repo.playFavorite("FV:2/1", "Jazz Mix"))
        assertTrue(
            "LOADING_FAVORITE leaked after success",
            repo.widgetState.value.pendingOperations.none { it.type == WidgetOperationType.LOADING_FAVORITE }
        )
        local.playFavoriteResult = false
        assertFalse(repo.playFavorite("FV:2/1", "Jazz Mix"))
        assertTrue(
            "LOADING_FAVORITE leaked after failure",
            repo.widgetState.value.pendingOperations.none { it.type == WidgetOperationType.LOADING_FAVORITE }
        )

        // 3. Grouping apply adds requested speaker and retires APPLYING_GROUPING (even on partial failure).
        local.addToGroupResults["192.168.1.10"] = false
        assertFalse(repo.applyGroupingDraft(setOf("RINCON_KITCHEN", "RINCON_LIVING"), expectedTargetId = "RINCON_KITCHEN"))
        assertTrue("192.168.1.10" in local.addedMembers)
        assertTrue(
            "APPLYING_GROUPING leaked after partial failure",
            repo.widgetState.value.pendingOperations.none { it.type == WidgetOperationType.APPLYING_GROUPING }
        )
        assertEquals(
            "Some speakers could not be regrouped. Review the selection and try again.",
            repo.widgetState.value.errorMessage
        )
    }

    @Test
    fun `unknown command operation is recorded on ambiguous timeout and retired on next confirmed poll`() = runBlocking {
        val local = FakeLocalTransport()
        val env = FakeEnvironment(now = 10_000L)
        local.discovered = listOf(DiscoveredSpeaker("192.168.1.10", 1400, "RINCON_LIVING", "Living Room"))
        local.topologyByIp["192.168.1.10"] = twoRoomTopology()
        local.transportByIp["192.168.1.10"] = TransportInfo("PAUSED_PLAYBACK", "OK", "1")
        local.positionByIp["192.168.1.10"] = PositionInfo(1, "0:03:00", "uri", "0:00:10", TrackMetadata("Song", "Artist", "Album", null, "0:03:00"))
        local.volumeByIp["192.168.1.10"] = VolumeInfo(30)

        val repo = buildRepo(local = local, env = env)
        assertTrue(repo.discoverAndConnect())
        repo.pollAndUpdate()

        local.playOutcomeResult = CommandTransportOutcome.UNKNOWN
        assertFalse(repo.play())
        assertTrue(
            repo.widgetState.value.pendingOperations.any {
                it.type == WidgetOperationType.COMMAND && it.phase == WidgetOperationPhase.UNKNOWN
            }
        )

        env.now += 1_000L
        repo.pollAndUpdate()
        assertTrue(
            "Confirmed poll should retire older UNKNOWN command operations",
            repo.widgetState.value.pendingOperations.isEmpty()
        )
    }

    @Test
    fun `cloud fallback populates activeZoneId and artwork when local discovery finds no speakers`() = runBlocking {
        val local = FakeLocalTransport() // no discovered speakers
        val cloud = FakeCloudTransport(
            isLoggedIn = true,
            playbackStatus = SonosWidgetState(
                playbackState = PlaybackState.PLAYING,
                currentTrack = Track(name = "Cloud Track", artist = "Cloud Artist", artUrl = "https://img.example/c.jpg"),
                activeZone = Zone(id = "RINCON_CLOUD", displayName = "Office", groupId = "g1", isGroupCoordinator = true),
                connectionMode = ConnectionMode.CLOUD
            )
        )
        val artwork = FakeArtworkStore()
        val repo = buildRepo(local = local, cloud = cloud, artwork = artwork)

        assertTrue(repo.discoverAndConnect())
        assertEquals(ConnectionMode.CLOUD, repo.activeConnectionMode)
        assertEquals("RINCON_CLOUD", repo.widgetState.value.activeZone.id)
        assertEquals(1, artwork.loadCalls)
    }
}
