package com.sycamorecreek.sonoswidget.data

import android.util.Log
import com.sycamorecreek.sonoswidget.sonos.local.ZoneGroup
import com.sycamorecreek.sonoswidget.sonos.local.ZoneGroupMember
import com.sycamorecreek.sonoswidget.widget.ConnectionMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first

/**
 * Walks the tiered speaker discovery and connection fallback chain:
 *   0. Saved speaker IP (unicast probe + [SavedSpeakerTargetPolicy] DHCP guard)
 *   1. Local SSDP/mDNS discovery + coordinator resolution
 *   2. User-configured manual speaker IPs
 *   3. Sonos Cloud REST API fallback
 *
 * Also owns room-coordinator probing (`findPlayingCoordinator`,
 * `findBestCoordinator`, `adoptCoordinator`). Pure JVM-testable via seams.
 */
internal class SonosDiscoveryEngine(
    private val local: LocalSonosTransport,
    private val cloud: CloudSonosTransport,
    private val preferences: SonosPreferencesStore,
    private val session: RepositorySessionState,
    private val statePublisher: WidgetStatePublisher,
    private val artworkPipeline: ArtworkPipeline,
    private val environment: RepositoryEnvironment,
    private val onDiscardVolumeIntent: suspend () -> Unit,
    private val onRetireConfirmedUnknown: suspend (Long) -> Unit
) {

    companion object {
        private const val TAG = "SonosDiscoveryEngine"
    }

    private data class CoordinatorProbe(
        val member: ZoneGroupMember,
        val transportState: String?
    )

    suspend fun discoverAndConnect(): Boolean {
        // Must run before discovery or any new preference write so legacy installs
        // retain their historical follow behaviour.
        preferences.migrateExperiencePreferences()

        session.clearErrorStates()

        Log.d(
            TAG,
            "discoverAndConnect: onWifi=${environment.isOnWifi()}, " +
                "hasPermission=${local.hasLocalNetworkPermission()}"
        )

        if (trySavedSpeaker()) return true
        if (tryLocalDiscovery()) return true
        if (tryManualIps()) return true

        if (!local.hasLocalNetworkPermission() && !session.permissionHintShown) {
            session.permissionHintShown = true
        }

        if (tryCloudFallback()) return true

        Log.w(TAG, "All connection methods failed — entering offline state")
        return false
    }

    /**
     * Step 0: unicast probe to the saved speaker IP, verified through
     * [SavedSpeakerTargetPolicy] so a DHCP lease swap cannot hijack another room.
     */
    suspend fun trySavedSpeaker(): Boolean {
        if (!environment.isOnWifi()) return false
        val saved = preferences.activeSpeaker.first() ?: return false

        Log.d(TAG, "Step 0: Probing saved speaker ${saved.zoneName} @ ${saved.ip}:${saved.port}")
        val info = local.getTransportInfo(saved.ip, saved.port)
        if (info == null) {
            Log.d(TAG, "Step 0: Saved speaker not reachable")
            return false
        }

        val zoneGroups = local.getZoneGroupState(saved.ip, saved.port)
        val target = SavedSpeakerTargetPolicy.resolveTarget(saved.zoneId, zoneGroups)
        if (target == null) {
            Log.d(
                TAG,
                "Step 0: ${saved.ip} answered but ${saved.zoneName} could not be confirmed — " +
                    "falling through to discovery rather than controlling another room"
            )
            return false
        }

        session.cachedZoneGroups = zoneGroups
        session.lastZoneRefreshMs = environment.nowMs()

        if (target.ip != saved.ip) {
            val reason =
                if (SavedSpeakerTargetPolicy.addressStillBelongsToRoom(saved.zoneId, saved.ip, zoneGroups)) {
                    "grouping changed while we were away"
                } else {
                    "the saved address now belongs to another speaker"
                }
            Log.d(TAG, "Step 0: Retargeting to ${target.zoneName} @ ${target.ip} — $reason")
        }

        session.activeSpeakerIp = target.ip
        session.activeSpeakerPort = target.port
        session.activeZoneId = target.uuid
        if (target.ip != saved.ip || target.uuid != saved.zoneId) {
            preferences.saveActiveSpeaker(target.uuid, target.zoneName, target.ip, target.port)
        }

        session.stoppedSinceMs = 0L
        session.cacheConnection(ConnectionMode.LOCAL_SSDP)
        Log.d(TAG, "Step 0: Reconnected to saved speaker")
        return true
    }

    suspend fun tryLocalDiscovery(): Boolean {
        if (!local.hasLocalNetworkPermission()) {
            Log.w(TAG, "Step 1: No network permission — skipping local discovery")
            return false
        }

        Log.d(TAG, "Step 1: Running SSDP/mDNS discovery...")
        val speakers = local.discoverSpeakers()
        if (speakers.isEmpty()) {
            Log.d(TAG, "Step 1: No speakers found via SSDP/mDNS")
            return false
        }

        // Fall through discovered speakers until one returns the household topology.
        var anySpeaker = speakers.first()
        var zoneGroups: List<ZoneGroup>? = null
        for (candidate in speakers) {
            Log.d(TAG, "Step 1: Querying topology via ${candidate.displayName} @ ${candidate.ip}:${candidate.port}")
            val result = local.getZoneGroupState(candidate.ip, candidate.port)
            if (!result.isNullOrEmpty()) {
                anySpeaker = candidate
                zoneGroups = result
                break
            }
        }

        if (!zoneGroups.isNullOrEmpty()) {
            session.cachedZoneGroups = zoneGroups
            session.lastZoneRefreshMs = environment.nowMs()

            val savedActive = preferences.activeSpeaker.first()
            val savedCoordinator = if (savedActive != null) {
                zoneGroups.firstOrNull { g ->
                    g.members.any { m -> m.uuid == savedActive.zoneId }
                }?.members?.find { it.isCoordinator }
            } else null

            val roomFollow = preferences.getRoomFollowPreferences()

            val verifiedSavedCoordinator = if (savedCoordinator != null) {
                val info = local.getTransportInfo(savedCoordinator.ip, savedCoordinator.port)
                if (info != null && (
                        roomFollow.mode == SonosPreferences.RoomFollowMode.STAY_WITH_ROOM ||
                            info.state == "PLAYING"
                    )
                ) savedCoordinator else null
            } else null

            val bestCoordinator = when {
                roomFollow.mode == SonosPreferences.RoomFollowMode.STAY_WITH_ROOM &&
                    roomFollow.target != null -> {
                    resolvePreferredCoordinator(zoneGroups, roomFollow.target)
                }
                roomFollow.mode == SonosPreferences.RoomFollowMode.STAY_WITH_ROOM -> {
                    verifiedSavedCoordinator
                }
                else -> verifiedSavedCoordinator ?: findBestCoordinator(zoneGroups)
            }

            if (bestCoordinator != null) {
                session.activeSpeakerIp = bestCoordinator.ip
                session.activeSpeakerPort = bestCoordinator.port
                session.activeZoneId = bestCoordinator.uuid
                Log.d(TAG, "Step 1: Selected coordinator ${bestCoordinator.zoneName} @ ${bestCoordinator.ip}")
            } else if (
                roomFollow.mode == SonosPreferences.RoomFollowMode.STAY_WITH_ROOM &&
                roomFollow.target != null
            ) {
                Log.w(TAG, "Selected room '${roomFollow.target.name}' is unavailable; not redirecting")
                return false
            } else {
                val coordinator = session.findCoordinator(zoneGroups, anySpeaker)
                if (coordinator != null) {
                    session.activeSpeakerIp = coordinator.ip
                    session.activeSpeakerPort = coordinator.port
                    session.activeZoneId = coordinator.uuid
                } else {
                    session.activeSpeakerIp = anySpeaker.ip
                    session.activeSpeakerPort = anySpeaker.port
                    session.activeZoneId = anySpeaker.id
                }
            }
        } else {
            session.activeSpeakerIp = anySpeaker.ip
            session.activeSpeakerPort = anySpeaker.port
            session.activeZoneId = anySpeaker.id
        }

        val ip = session.activeSpeakerIp ?: return false
        val zoneId = session.activeZoneId ?: anySpeaker.id
        val zoneName = session.cachedZoneGroups?.flatMap { it.members }
            ?.find { it.uuid == zoneId }?.zoneName ?: anySpeaker.displayName
        preferences.saveActiveSpeaker(zoneId, zoneName, ip, session.activeSpeakerPort)

        session.stoppedSinceMs = 0L
        session.cacheConnection(ConnectionMode.LOCAL_SSDP)
        return true
    }

    suspend fun tryManualIps(): Boolean {
        val manualIps = preferences.getManualIps()
        if (manualIps.isEmpty()) {
            Log.d(TAG, "Step 2: No manual IPs configured")
            return false
        }

        Log.d(TAG, "Step 2: Trying ${manualIps.size} manual IP(s): $manualIps")
        for (ip in manualIps) {
            val info = local.getTransportInfo(ip)
            if (info != null) {
                session.activeSpeakerIp = ip
                session.activeSpeakerPort = 1400
                Log.d(TAG, "Step 2: Manual IP $ip responded")

                val zoneGroups = local.getZoneGroupState(ip, 1400)
                if (zoneGroups != null) {
                    session.cachedZoneGroups = zoneGroups
                    session.lastZoneRefreshMs = environment.nowMs()

                    val coordinator = session.findCoordinatorByIp(zoneGroups, ip)
                    if (coordinator != null && coordinator.ip != ip) {
                        Log.d(TAG, "Step 2: Redirecting manual IP $ip to ${coordinator.zoneName} @ ${coordinator.ip}")
                        session.activeSpeakerIp = coordinator.ip
                        session.activeSpeakerPort = coordinator.port
                        session.activeZoneId = coordinator.uuid
                    } else {
                        session.activeZoneId = coordinator?.uuid
                    }
                }

                val resolvedName = session.cachedZoneGroups
                    ?.flatMap { it.members }
                    ?.find { it.uuid == session.activeZoneId }
                    ?.zoneName
                    ?: "Manual"
                preferences.saveActiveSpeaker(
                    session.activeZoneId ?: ip,
                    resolvedName,
                    session.activeSpeakerIp ?: ip,
                    session.activeSpeakerPort
                )
                session.cacheConnection(ConnectionMode.LOCAL_MANUAL_IP)
                return true
            }
        }

        Log.d(TAG, "Step 2: No manual IPs responded")
        return false
    }

    suspend fun tryCloudFallback(): Boolean {
        Log.d(TAG, "Step 3: Cloud isLoggedIn=${cloud.isLoggedIn}")
        if (!cloud.isLoggedIn) {
            Log.d(TAG, "Step 3: Cloud not available (not logged in)")
            return false
        }

        Log.d(TAG, "Step 3: Trying Sonos Cloud API...")
        val pollSnapshot = statePublisher.snapshot()
        val pollStartedAtMs = environment.nowMs()
        val cloudState = cloud.getPlaybackStatus()
        if (cloudState != null) {
            Log.d(TAG, "Step 3: Cloud API connected — ${cloudState.zones.size} zone(s), state=${cloudState.playbackState}")
            session.activeSpeakerIp = null
            session.activeZoneId = cloudState.activeZone.id.ifBlank { null }
            val artworkVersion = session.artworkVersionFor(cloudState)
            val published = cloudState.copy(
                artworkVersion = artworkVersion.takeIf { it == artworkPipeline.publishedArtworkVersion },
                lastEssentialRefreshMs = pollStartedAtMs,
                isContentStale = false,
                isOffline = false,
                isReconnecting = false,
                isRateLimited = false,
                isUpdating = false,
                errorMessage = session.expiredErrorMessage(statePublisher.current.errorMessage)
            )
            statePublisher.publishPoll(session.applyOptimisticOverrides(published), pollSnapshot)
            onRetireConfirmedUnknown(pollStartedAtMs)
            session.cacheConnection(ConnectionMode.CLOUD)
            val enrichmentSnapshot = statePublisher.snapshot()
            artworkPipeline.enrichArtworkAndPublish(
                artUrl = published.currentTrack.artUrl,
                artworkVersion = artworkVersion,
                speakerIp = null,
                enrichmentSnapshot = enrichmentSnapshot,
                isStillCurrent = { session.activeConnectionMode == ConnectionMode.CLOUD }
            )
            return true
        }

        Log.d(TAG, "Step 3: Cloud API failed")
        return false
    }

    /**
     * Moves the poll target to [coordinator] outside an explicit room switch.
     * Room-scoped caches and optimism belong to the old room; favorites stay.
     */
    suspend fun adoptCoordinator(coordinator: ZoneGroupMember) {
        onDiscardVolumeIntent()
        session.discardRoomScopedOptimism()
        ++session.roomTargetGeneration
        session.activeSpeakerIp = coordinator.ip
        session.activeSpeakerPort = coordinator.port
        session.activeZoneId = coordinator.uuid
        session.clearRoomScopedCaches(clearFavorites = false)
        preferences.saveActiveSpeaker(coordinator.uuid, coordinator.zoneName, coordinator.ip, coordinator.port)
    }

    /**
     * Probes every group coordinator and returns a different coordinator that is
     * playing, per [PlayingRoomPolicy].
     */
    suspend fun findPlayingCoordinator(ip: String, port: Int): ZoneGroupMember? {
        val groups = local.getZoneGroupState(ip, port)
        if (groups.isNullOrEmpty()) return null
        session.cachedZoneGroups = groups
        session.lastZoneRefreshMs = environment.nowMs()
        val coordinators = groups.mapNotNull { group -> group.members.find { it.isCoordinator } }
        val probes = coroutineScope {
            coordinators.map { coordinator ->
                async(Dispatchers.IO) {
                    val state = local.getTransportInfo(coordinator.ip, coordinator.port)?.state
                    PlayingRoomPolicy.Probe(coordinator.uuid, state)
                }
            }.awaitAll()
        }
        val pickedId = PlayingRoomPolicy.pick(probes, session.activeZoneId) ?: return null
        return coordinators.find { it.uuid == pickedId }
    }

    suspend fun findBestCoordinator(zoneGroups: List<ZoneGroup>): ZoneGroupMember? {
        val coordinators = zoneGroups.mapNotNull { group -> group.members.find { it.isCoordinator } }
        if (coordinators.isEmpty()) return null
        if (coordinators.size == 1) return coordinators.first()

        val probes: List<CoordinatorProbe> = coroutineScope {
            coordinators.map { coordinator ->
                async(Dispatchers.IO) {
                    val info = local.getTransportInfo(coordinator.ip, coordinator.port)
                    CoordinatorProbe(coordinator, info?.state)
                }
            }.awaitAll()
        }

        return probes.find { it.transportState == "PLAYING" }?.member
            ?: probes.find { it.transportState == "PAUSED_PLAYBACK" }?.member
            ?: probes.find { it.transportState != null }?.member
            ?: coordinators.first()
    }

    private suspend fun resolvePreferredCoordinator(
        zoneGroups: List<ZoneGroup>,
        target: SonosPreferences.DefaultZone?
    ): ZoneGroupMember? {
        val preferredId = target?.id ?: return null
        val group = zoneGroups.firstOrNull { g ->
            g.members.any { m -> m.uuid == preferredId }
        } ?: return null

        val coordinator = group.members.find { it.isCoordinator } ?: return null
        val info = local.getTransportInfo(coordinator.ip, coordinator.port) ?: return null
        Log.d(TAG, "Preferred zone '${target.name.trim()}' → coordinator ${coordinator.zoneName} @ ${coordinator.ip}")
        return coordinator
    }
}
