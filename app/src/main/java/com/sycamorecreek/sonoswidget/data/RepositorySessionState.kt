package com.sycamorecreek.sonoswidget.data

import com.sycamorecreek.sonoswidget.sonos.local.DiscoveredSpeaker
import com.sycamorecreek.sonoswidget.sonos.local.FavoriteInfo
import com.sycamorecreek.sonoswidget.sonos.local.QueueItemInfo
import com.sycamorecreek.sonoswidget.sonos.local.TransportSettings
import com.sycamorecreek.sonoswidget.sonos.local.ZoneGroup
import com.sycamorecreek.sonoswidget.sonos.local.ZoneGroupMember
import com.sycamorecreek.sonoswidget.widget.ConnectionMode
import com.sycamorecreek.sonoswidget.widget.PlaybackState
import com.sycamorecreek.sonoswidget.widget.QueueItem
import com.sycamorecreek.sonoswidget.widget.SonosWidgetState
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe mutable session state shared across [SonosRepository] and its
 * extracted coordinators ([SonosDiscoveryEngine], [SonosPollCoordinator],
 * [GroupingCoordinator], [ArtworkPipeline]).
 *
 * Pure JVM class — holds no Android [android.content.Context] references.
 */
internal class RepositorySessionState(
    private val nowMs: () -> Long = System::currentTimeMillis
) {
    companion object {
        const val ZONE_REFRESH_INTERVAL_MS = 60_000L
        const val METADATA_REFRESH_INTERVAL_MS = 15_000L
        const val FAVORITES_REFRESH_INTERVAL_MS = 300_000L
        const val CONNECTION_CACHE_MS = 30_000L
        const val COMMAND_TIMEOUT_MS = 3_000L
        const val OPTIMISTIC_HOLD_MS = 2_000L
        const val RATE_LIMIT_BACKOFF_MS = 30_000L
        const val ERROR_BANNER_DISMISS_MS = 5_000L
        const val OFFLINE_CHECK_INTERVAL_MS = 60_000L
        const val STOPPED_RESCAN_THRESHOLD_MS = 30_000L
    }

    // Connection mode tracking
    @Volatile var activeConnectionMode: ConnectionMode = ConnectionMode.DISCONNECTED
    @Volatile var lastConnectionValidMs: Long = 0L

    // Speaker target tracking (local modes only)
    @Volatile var activeSpeakerIp: String? = null
    @Volatile var activeSpeakerPort: Int = 1400
    @Volatile var activeZoneId: String? = null
    /** Increments for every explicit room intent, invalidating older callbacks. */
    @Volatile var roomTargetGeneration: Long = 0L

    @Volatile var cachedZoneGroups: List<ZoneGroup>? = null
    @Volatile var lastZoneRefreshMs: Long = 0L
    @Volatile var forceZoneRefreshUntilMs: Long = 0L

    @Volatile var cachedQueue: List<QueueItemInfo>? = null
    @Volatile var lastQueueTrackNum: Int = -1
    @Volatile var cachedTransportSettings: TransportSettings? = null
    @Volatile var lastTransportSettingsMs: Long = 0L
    @Volatile var lastMediaInfoMs: Long = 0L
    @Volatile var cachedSource: String = ""
    @Volatile var cachedMuted: Boolean = false
    @Volatile var lastMuteMs: Long = 0L
    @Volatile var muteDirty: Boolean = false
    @Volatile var cachedFavorites: List<FavoriteInfo>? = null
    @Volatile var lastFavoritesMs: Long = 0L
    @Volatile var cachedQuickPlayPicks: List<QuickPlayPolicy.Pick?>? = null

    /** Guards against re-running local discovery more than once within one poll cycle. */
    @Volatile var localRecoveryAttempted: Boolean = false

    // Optimistic UI overrides
    @Volatile var optimisticPlayback: PlaybackState? = null
    @Volatile var optimisticPlaybackUntilMs: Long = 0L
    @Volatile var optimisticPlaybackOwnership: WidgetStateRevisionPolicy.Ownership? = null
    @Volatile var optimisticVolume: Int? = null
    @Volatile var optimisticVolumeUntilMs: Long = 0L
    @Volatile var optimisticVolumeOwnership: WidgetStateRevisionPolicy.Ownership? = null
    @Volatile var optimisticMuteOwnership: WidgetStateRevisionPolicy.Ownership? = null

    // Error & rate-limit tracking
    @Volatile var rateLimitedUntilMs: Long = 0L
    @Volatile var permissionHintShown: Boolean = false
    @Volatile var errorBannerExpiresMs: Long = 0L

    // Offline speaker detection throttling
    @Volatile var cachedOfflineSpeakers: Set<String> = emptySet()
    @Volatile var lastOfflineCheckMs: Long = 0L

    // Smart speaker re-evaluation
    @Volatile var stoppedSinceMs: Long = 0L
    val findPlayingRequested = AtomicBoolean(false)

    // Monotonic operation id generator
    private val operationSequence = AtomicLong(0L)

    fun nextOperationId(prefix: String): String = "$prefix-${operationSequence.incrementAndGet()}"

    val isConnected: Boolean
        get() = activeSpeakerIp != null || activeConnectionMode == ConnectionMode.CLOUD

    fun isConnectionCached(): Boolean =
        activeConnectionMode != ConnectionMode.DISCONNECTED &&
            nowMs() - lastConnectionValidMs < CONNECTION_CACHE_MS

    fun cacheConnection(mode: ConnectionMode) {
        activeConnectionMode = mode
        lastConnectionValidMs = nowMs()
    }

    fun clearErrorStates() {
        rateLimitedUntilMs = 0L
    }

    fun expiredErrorMessage(currentErrorMessage: String?): String? {
        if (errorBannerExpiresMs == 0L) return null
        return if (nowMs() < errorBannerExpiresMs) {
            currentErrorMessage
        } else {
            errorBannerExpiresMs = 0L
            null
        }
    }

    /** A room switch is a new destination; no optimistic value may cross it. */
    fun discardRoomScopedOptimism() {
        optimisticPlayback = null
        optimisticPlaybackOwnership = null
        optimisticVolume = null
        optimisticVolumeOwnership = null
        optimisticMuteOwnership = null
    }

    /** Clears room-scoped auxiliary caches on a room change. */
    fun clearRoomScopedCaches(clearFavorites: Boolean = false) {
        cachedQueue = null
        if (clearFavorites) cachedFavorites = null
        cachedTransportSettings = null
        cachedSource = ""
        lastQueueTrackNum = -1
        lastMediaInfoMs = 0L
        stoppedSinceMs = 0L
    }

    /**
     * Re-applies any still-valid optimistic overrides on top of a freshly polled
     * state. Each override clears once the speaker agrees or its hold window expires.
     */
    fun applyOptimisticOverrides(state: SonosWidgetState): SonosWidgetState {
        val now = nowMs()
        var result = state

        optimisticPlayback?.let { target ->
            if (now >= optimisticPlaybackUntilMs || state.playbackState == target) {
                optimisticPlayback = null
            } else {
                result = result.copy(playbackState = target)
            }
        }
        optimisticVolume?.let { target ->
            if (now >= optimisticVolumeUntilMs || state.volume == target) {
                optimisticVolume = null
            } else {
                result = result.copy(volume = target)
            }
        }
        return result
    }

    /** True when the active coordinator's group contains more than one member. */
    fun isActiveGroupGrouped(): Boolean {
        val groups = cachedZoneGroups ?: return false
        val zoneId = activeZoneId ?: return false
        val group = groups.find { it.coordinatorId == zoneId } ?: return false
        return group.members.size > 1
    }

    fun isPollTargetCurrent(generation: Long, zoneId: String?, ip: String): Boolean =
        generation == roomTargetGeneration && zoneId == activeZoneId && ip == activeSpeakerIp

    fun isGroupingTargetCurrent(expectedTargetId: String, expectedGeneration: Long): Boolean =
        isGroupingTargetCurrent(expectedTargetId, activeZoneId, expectedGeneration, roomTargetGeneration)

    /** A stable media identity prevents a shared widget file being paired with old metadata. */
    fun artworkVersionFor(state: SonosWidgetState): String {
        val track = state.currentTrack
        return listOf(
            state.activeZone.id,
            track.artUrl.orEmpty(),
            track.name,
            track.artist,
            track.album
        ).joinToString("|")
    }

    fun mapQueueItems(soapItems: List<QueueItemInfo>?): List<QueueItem> {
        if (soapItems.isNullOrEmpty()) return emptyList()
        return soapItems.take(20).map { item ->
            QueueItem(
                trackName = item.title,
                artist = item.artist,
                thumbnailUrl = item.albumArtUri,
                position = item.position
            )
        }
    }

    fun findCoordinator(zoneGroups: List<ZoneGroup>, discoveredSpeaker: DiscoveredSpeaker): ZoneGroupMember? =
        findCoordinatorByIp(zoneGroups, discoveredSpeaker.ip)

    fun findCoordinatorByIp(zoneGroups: List<ZoneGroup>, ip: String): ZoneGroupMember? {
        for (group in zoneGroups) {
            if (group.members.any { it.ip == ip }) {
                return group.members.find { it.isCoordinator }
            }
        }
        return null
    }
}
