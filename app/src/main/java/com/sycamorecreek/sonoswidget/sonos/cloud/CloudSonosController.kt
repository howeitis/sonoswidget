package com.sycamorecreek.sonoswidget.sonos.cloud

import android.util.Log
import com.sycamorecreek.sonoswidget.service.WidgetStateMapper
import com.sycamorecreek.sonoswidget.widget.ConnectionMode
import com.sycamorecreek.sonoswidget.widget.PlaybackState
import com.sycamorecreek.sonoswidget.widget.RepeatMode
import com.sycamorecreek.sonoswidget.widget.SonosWidgetState
import com.sycamorecreek.sonoswidget.widget.Track
import com.sycamorecreek.sonoswidget.widget.Zone
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

/**
 * High-level Sonos controller that uses the Sonos Cloud REST API.
 *
 * Mirrors the interface pattern of [LocalSonosController] so that
 * [SonosRepository] can route commands to either controller transparently.
 *
 * Requires a valid OAuth session managed by [SonosOAuthManager].
 * All methods automatically ensure a valid access token before making API calls.
 */
class CloudSonosController(
    private val oAuthManager: SonosOAuthManager,
    private val api: SonosCloudApi = SonosCloudApi()
) {

    companion object {
        private const val TAG = "CloudSonosController"
        private const val GROUPS_REFRESH_INTERVAL_MS = 60_000L
    }

    // Cached household, group selection, and throttled topology snapshot
    @Volatile private var cachedHouseholdId: String? = null
    @Volatile private var cachedGroupId: String? = null
    @Volatile private var cachedGroups: List<SonosCloudApi.CloudGroup> = emptyList()
    @Volatile private var cachedPlayers: List<SonosCloudApi.CloudPlayer> = emptyList()
    @Volatile private var lastGroupsRefreshMs: Long = 0L

    /**
     * Polls the full playback state from the Sonos Cloud API and
     * returns a complete [SonosWidgetState].
     *
     * This is the cloud equivalent of the local controller's poll flow.
     */
    suspend fun getPlaybackStatus(): SonosWidgetState? {
        val initialToken = oAuthManager.ensureValidToken() ?: run {
            Log.w(TAG, "No valid token — login required")
            return null
        }

        return fetchPlaybackStatus(initialToken) ?: run {
            if (!api.lastResponseWasUnauthorized) return null
            val refreshed = oAuthManager.forceRefreshToken(initialToken) ?: return null
            fetchPlaybackStatus(refreshed)
        }
    }

    private suspend fun fetchPlaybackStatus(token: String): SonosWidgetState? {
        val householdId = resolveHousehold(token) ?: return null
        val now = System.currentTimeMillis()
        val needTopology = cachedGroups.isEmpty() || now - lastGroupsRefreshMs >= GROUPS_REFRESH_INTERVAL_MS
        val (groups, players) = if (needTopology) {
            val fresh = api.getGroups(token, householdId) ?: return null
            cachedGroups = fresh.first
            cachedPlayers = fresh.second
            lastGroupsRefreshMs = now
            fresh
        } else {
            cachedGroups to cachedPlayers
        }

        if (groups.isEmpty()) {
            Log.w(TAG, "No groups found in household")
            return null
        }

        // Match either by cloud group ID or by a member player ID (Zone.id).
        val requested = cachedGroupId
        val group = if (requested != null) {
            groups.find { it.id == requested || requested in it.playerIds } ?: groups.first()
        } else {
            groups.first()
        }
        cachedGroupId = group.id

        // Fetch playback, metadata, and volume concurrently.
        val (playbackStatus, trackInfo, volumeInfo) = coroutineScope {
            val playback = async { api.getPlaybackStatus(token, group.id) }
            val metadata = async { api.getMetadata(token, group.id) }
            val volume = async { api.getVolume(token, group.id) }
            Triple(playback.await(), metadata.await(), volume.await())
        }
        if (playbackStatus == null && trackInfo == null && volumeInfo == null) {
            return null
        }

        // Map cloud groups to widget zones
        val zones = groups.flatMap { g ->
            g.playerIds.map { playerId ->
                val player = players.find { it.id == playerId }
                Zone(
                    id = playerId,
                    displayName = player?.name ?: "Player $playerId",
                    groupId = g.id,
                    isGroupCoordinator = playerId == g.coordinatorId
                )
            }
        }

        val activeZone = zones.find { it.id == group.coordinatorId }
            ?: zones.firstOrNull()
            ?: Zone()
        val currentTrack = Track(
            name = trackInfo?.name ?: "",
            artist = trackInfo?.artist ?: "",
            album = trackInfo?.album ?: "",
            artUrl = trackInfo?.imageUrl,
            durationMs = trackInfo?.durationMillis ?: 0L,
            elapsedMs = playbackStatus?.positionMillis ?: 0L
        )
        val capabilities = WidgetStateMapper.capabilitiesFor(
            connectionMode = ConnectionMode.CLOUD,
            track = currentTrack,
            currentSource = "",
            hasQueue = false,
            hasFavorites = false,
            hasLocalGrouping = false
        )

        return SonosWidgetState(
            playbackState = mapCloudPlaybackState(playbackStatus?.playbackState),
            currentTrack = currentTrack,
            activeZone = activeZone,
            volume = volumeInfo?.volume ?: 50,
            volumeMuted = volumeInfo?.muted ?: false,
            zones = zones,
            shuffleEnabled = playbackStatus?.shuffleEnabled ?: false,
            repeatMode = mapCloudRepeatMode(
                playbackStatus?.repeatEnabled ?: false,
                playbackStatus?.repeatOneEnabled ?: false
            ),
            capabilities = capabilities,
            connectionMode = ConnectionMode.CLOUD,
            lastUpdatedMs = System.currentTimeMillis()
        )
    }

    // ── Control commands ────────────────────────────

    suspend fun play(): Boolean = executeCommand { token, groupId -> api.play(token, groupId) }

    suspend fun pause(): Boolean = executeCommand { token, groupId -> api.pause(token, groupId) }

    suspend fun next(): Boolean = executeCommand { token, groupId -> api.skipToNext(token, groupId) }

    suspend fun previous(): Boolean = executeCommand { token, groupId -> api.skipToPrevious(token, groupId) }

    suspend fun setVolume(volume: Int): Boolean =
        executeCommand { token, groupId -> api.setVolume(token, groupId, volume.coerceIn(0, 100)) }

    suspend fun setShuffle(enabled: Boolean): Boolean =
        executeCommand { token, groupId -> api.setPlayModes(token, groupId, shuffle = enabled) }

    suspend fun setRepeat(repeatMode: RepeatMode): Boolean =
        executeCommand { token, groupId ->
            when (repeatMode) {
                RepeatMode.NONE -> api.setPlayModes(token, groupId, repeat = false, repeatOne = false)
                RepeatMode.ALL -> api.setPlayModes(token, groupId, repeat = true, repeatOne = false)
                RepeatMode.ONE -> api.setPlayModes(token, groupId, repeat = false, repeatOne = true)
            }
        }

    /**
     * Switches the active group for cloud commands. Accepts either a cloud
     * group ID or a player ID (`Zone.id`), mapping player IDs to their parent
     * group when topology is already cached.
     */
    fun setActiveGroup(zoneOrGroupId: String) {
        val resolvedGroupId = cachedGroups.firstOrNull {
            it.id == zoneOrGroupId || zoneOrGroupId in it.playerIds
        }?.id ?: zoneOrGroupId
        cachedGroupId = resolvedGroupId
        Log.d(TAG, "Active group set to: $resolvedGroupId (requested=$zoneOrGroupId)")
    }

    fun clearCache() {
        cachedHouseholdId = null
        cachedGroupId = null
        cachedGroups = emptyList()
        cachedPlayers = emptyList()
        lastGroupsRefreshMs = 0L
    }

    val isLoggedIn: Boolean
        get() = oAuthManager.isLoggedIn

    /** True if the last cloud API call returned HTTP 429 (rate limited). */
    val isRateLimited: Boolean
        get() = api.lastResponseWasRateLimited

    // ── Private helpers ─────────────────────────────

    private suspend fun executeCommand(
        block: suspend (token: String, groupId: String) -> Boolean
    ): Boolean {
        val (token, groupId) = resolveTokenAndGroup() ?: return false
        if (block(token, groupId)) return true
        if (!api.lastResponseWasUnauthorized) return false
        val refreshed = oAuthManager.forceRefreshToken(token) ?: return false
        return block(refreshed, groupId)
    }

    private suspend fun resolveHousehold(token: String): String? {
        cachedHouseholdId?.let { return it }

        val households = api.getHouseholds(token)
        if (households.isNullOrEmpty()) {
            Log.w(TAG, "No households found")
            return null
        }

        cachedHouseholdId = households.first().id
        return cachedHouseholdId
    }

    private suspend fun resolveTokenAndGroup(): Pair<String, String>? {
        val token = oAuthManager.ensureValidToken() ?: run {
            Log.w(TAG, "No valid token")
            return null
        }

        val knownGroupId = cachedGroupId?.takeIf { id ->
            cachedGroups.any { it.id == id }
        }
        val groupId = knownGroupId ?: run {
            val householdId = resolveHousehold(token) ?: return null
            val (groups, players) = api.getGroups(token, householdId) ?: return null
            cachedGroups = groups
            cachedPlayers = players
            lastGroupsRefreshMs = System.currentTimeMillis()
            if (groups.isEmpty()) return null
            val requested = cachedGroupId
            val matched = if (requested != null) {
                groups.find { it.id == requested || requested in it.playerIds } ?: groups.first()
            } else {
                groups.first()
            }
            cachedGroupId = matched.id
            matched.id
        }

        return Pair(token, groupId)
    }

    private fun mapCloudPlaybackState(state: String?): PlaybackState {
        return when (state) {
            "PLAYBACK_STATE_PLAYING" -> PlaybackState.PLAYING
            "PLAYBACK_STATE_PAUSED" -> PlaybackState.PAUSED
            "PLAYBACK_STATE_BUFFERING" -> PlaybackState.TRANSITIONING
            else -> PlaybackState.STOPPED
        }
    }

    private fun mapCloudRepeatMode(repeat: Boolean, repeatOne: Boolean): RepeatMode {
        return when {
            repeatOne -> RepeatMode.ONE
            repeat -> RepeatMode.ALL
            else -> RepeatMode.NONE
        }
    }
}
