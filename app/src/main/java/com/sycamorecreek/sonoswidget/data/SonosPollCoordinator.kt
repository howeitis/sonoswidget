package com.sycamorecreek.sonoswidget.data

import android.util.Log
import com.sycamorecreek.sonoswidget.service.WidgetStateMapper
import com.sycamorecreek.sonoswidget.widget.ConnectionMode
import com.sycamorecreek.sonoswidget.widget.Favorite
import com.sycamorecreek.sonoswidget.widget.SonosWidgetState
import com.sycamorecreek.sonoswidget.widget.WidgetOperationPhase
import com.sycamorecreek.sonoswidget.widget.WidgetOperationType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * Coordinates local UPnP and Sonos Cloud polling cycles, secondary queue /
 * favorites enrichment, post-publish offline speaker probing, and local-to-cloud
 * failure fallback.
 *
 * Pure JVM-testable via [LocalSonosTransport], [CloudSonosTransport],
 * [SonosPreferencesStore], [ArtworkPipeline], [SpeakerReachabilityProbe], and
 * [WidgetStatePublisher].
 */
internal class SonosPollCoordinator(
    private val local: LocalSonosTransport,
    private val cloud: CloudSonosTransport,
    private val preferences: SonosPreferencesStore,
    private val session: RepositorySessionState,
    private val statePublisher: WidgetStatePublisher,
    private val discoveryEngine: SonosDiscoveryEngine,
    private val artworkPipeline: ArtworkPipeline,
    private val reachabilityProbe: SpeakerReachabilityProbe,
    private val environment: RepositoryEnvironment
) {

    companion object {
        private const val TAG = "SonosPollCoordinator"
    }

    suspend fun pollLocal(findPlaying: Boolean = false): SonosWidgetState? {
        val ip = session.activeSpeakerIp ?: return null
        val port = session.activeSpeakerPort
        val targetGeneration = session.roomTargetGeneration
        val targetZoneId = session.activeZoneId
        val pollStartedAtMs = environment.nowMs()
        val pollSnapshot = statePublisher.snapshot()
        val (transportInfo, positionInfo, volumeInfo) = local.pollPlaybackState(ip, port)

        if (!session.isPollTargetCurrent(targetGeneration, targetZoneId, ip)) return null

        if (transportInfo == null && positionInfo == null && volumeInfo == null) {
            Log.w(TAG, "All local polls failed — speaker at $ip may be unreachable")
            return handleLocalFailure()
        }

        val transportState = transportInfo?.state
        if (findPlaying && transportState != "PLAYING" && transportState != "TRANSITIONING") {
            val playing = discoveryEngine.findPlayingCoordinator(ip, port)
            if (playing != null) {
                Log.d(TAG, "Find playing: switching to ${playing.zoneName} @ ${playing.ip}")
                discoveryEngine.adoptCoordinator(playing)
                return pollLocal()
            }
            Log.d(TAG, "Find playing: no other room is playing — staying on ${session.activeZoneId}")
        }

        if (transportState == "STOPPED" || transportState == "NO_MEDIA_PRESENT") {
            val now2 = environment.nowMs()
            if (session.stoppedSinceMs == 0L) {
                session.stoppedSinceMs = now2
            } else if (
                preferences.getRoomFollowPreferences().mode == SonosPreferences.RoomFollowMode.FOLLOW_PLAYING_MUSIC &&
                now2 - session.stoppedSinceMs >= RepositorySessionState.STOPPED_RESCAN_THRESHOLD_MS
            ) {
                Log.d(TAG, "Speaker STOPPED for ${(now2 - session.stoppedSinceMs) / 1000}s — scanning for playing coordinator")
                session.stoppedSinceMs = now2

                val freshGroups = local.getZoneGroupState(ip, port)
                if (!freshGroups.isNullOrEmpty()) {
                    session.cachedZoneGroups = freshGroups
                    session.lastZoneRefreshMs = now2

                    val better = discoveryEngine.findBestCoordinator(freshGroups)
                    if (better != null && better.uuid != session.activeZoneId) {
                        Log.d(TAG, "Switching to playing coordinator: ${better.zoneName} @ ${better.ip}")
                        discoveryEngine.adoptCoordinator(better)
                        return pollLocal()
                    }
                }
            }
        } else {
            session.stoppedSinceMs = 0L
        }

        val now = environment.nowMs()
        val currentTrackNum = positionInfo?.trackNum ?: 0
        val trackChanged = currentTrackNum != session.lastQueueTrackNum

        val needZones = now - session.lastZoneRefreshMs > RepositorySessionState.ZONE_REFRESH_INTERVAL_MS ||
            session.cachedZoneGroups == null ||
            now < session.forceZoneRefreshUntilMs
        val needSettings = now - session.lastTransportSettingsMs > RepositorySessionState.METADATA_REFRESH_INTERVAL_MS ||
            session.cachedTransportSettings == null
        val needMediaInfo = trackChanged ||
            now - session.lastMediaInfoMs > RepositorySessionState.METADATA_REFRESH_INTERVAL_MS

        coroutineScope {
            val zonesDeferred = if (needZones) {
                async(Dispatchers.IO) { local.getZoneGroupState(ip, port) }
            } else null
            val settingsDeferred = if (needSettings) {
                async(Dispatchers.IO) { local.getTransportSettings(ip, port) }
            } else null
            val mediaDeferred = if (needMediaInfo) {
                async(Dispatchers.IO) { local.getMediaInfo(ip, port) }
            } else null

            zonesDeferred?.await()?.let { freshGroups ->
                session.cachedZoneGroups = freshGroups
                if (now >= session.forceZoneRefreshUntilMs) {
                    session.lastZoneRefreshMs = now
                }
            }
            if (settingsDeferred != null) {
                session.cachedTransportSettings = settingsDeferred.await() ?: session.cachedTransportSettings
                session.lastTransportSettingsMs = now
            }
            if (mediaDeferred != null) {
                val mediaInfo = mediaDeferred.await()
                session.cachedSource = WidgetStateMapper.mapCurrentSource(mediaInfo?.currentUri)
                session.lastMediaInfoMs = now
            }
        }
        val currentSource = session.cachedSource

        val grouped = session.isActiveGroupGrouped()
        val needMute = session.muteDirty ||
            now - session.lastMuteMs > RepositorySessionState.METADATA_REFRESH_INTERVAL_MS
        val groupVolume: Int? = coroutineScope {
            val muteDeferred = if (needMute) {
                async(Dispatchers.IO) {
                    if (grouped) local.getGroupMute(ip, port)
                    else local.getMute(ip, port)
                }
            } else null
            val groupVolDeferred = if (grouped) {
                async(Dispatchers.IO) { local.getGroupVolume(ip, port)?.volume }
            } else null

            if (muteDeferred != null) {
                session.cachedMuted = muteDeferred.await()?.muted ?: session.cachedMuted
                session.lastMuteMs = now
                session.muteDirty = false
            }
            groupVolDeferred?.await()
        }

        val favorites = session.cachedFavorites?.map {
            Favorite(id = it.id, title = it.title, artUrl = it.albumArtUri)
        } ?: emptyList()
        val quickPlayPicks = session.cachedQuickPlayPicks ?: preferences.getQuickPlayPicks().also {
            session.cachedQuickPlayPicks = it
        }
        val queueItems = session.mapQueueItems(session.cachedQueue)

        val isFirmwareUpdating = transportInfo?.state == "TRANSITIONING" &&
            positionInfo?.metadata == null &&
            positionInfo?.trackUri.isNullOrBlank()

        var state = WidgetStateMapper.buildState(
            transportInfo = transportInfo,
            positionInfo = positionInfo,
            volumeInfo = volumeInfo,
            zoneGroups = session.cachedZoneGroups,
            activeZoneId = session.activeZoneId,
            transportSettings = session.cachedTransportSettings,
            connectionMode = session.activeConnectionMode
        ).copy(
            queue = queueItems,
            favorites = favorites,
            quickPlay = QuickPlayPolicy.resolve(favorites, quickPlayPicks),
            currentSource = currentSource,
            volumeMuted = session.cachedMuted,
            isUpdating = isFirmwareUpdating,
            isOffline = false,
            isReconnecting = false,
            isRateLimited = environment.nowMs() < session.rateLimitedUntilMs,
            showPermissionHint = false,
            errorMessage = session.expiredErrorMessage(statePublisher.current.errorMessage),
            offlineSpeakerIds = session.cachedOfflineSpeakers,
            lastEssentialRefreshMs = now,
            isContentStale = false
        )

        state = state.copy(
            capabilities = WidgetStateMapper.capabilitiesFor(
                connectionMode = session.activeConnectionMode,
                track = state.currentTrack,
                currentSource = currentSource,
                hasQueue = queueItems.isNotEmpty(),
                hasFavorites = favorites.isNotEmpty(),
                hasLocalGrouping = session.cachedZoneGroups != null
            )
        )

        if (groupVolume != null) {
            state = state.copy(volume = groupVolume)
        }

        val artworkVersion = session.artworkVersionFor(state)
        state = state.copy(
            artworkVersion = artworkVersion.takeIf { it == artworkPipeline.publishedArtworkVersion }
        )
        state = session.applyOptimisticOverrides(state)
        if (!session.isPollTargetCurrent(targetGeneration, targetZoneId, ip)) return null
        statePublisher.publishPoll(state, pollSnapshot)
        retireConfirmedUnknownCommands(pollStartedAtMs)
        val enrichmentSnapshot = statePublisher.snapshot()

        // Secondary enrichment: browse queue and favorites in parallel only when due.
        val needFavorites = session.cachedFavorites == null ||
            now - session.lastFavoritesMs > RepositorySessionState.FAVORITES_REFRESH_INTERVAL_MS
        if (trackChanged || needFavorites) {
            coroutineScope {
                val queueDeferred = if (trackChanged) {
                    session.lastQueueTrackNum = currentTrackNum
                    async(Dispatchers.IO) {
                        local.browseQueue(ip, port, startIndex = currentTrackNum, count = 20)
                    }
                } else null
                val favDeferred = if (needFavorites) {
                    async(Dispatchers.IO) { local.browseFavorites(ip, port) }
                } else null

                if (queueDeferred != null) {
                    session.cachedQueue = queueDeferred.await()
                }
                favDeferred?.await()?.let {
                    session.cachedFavorites = it
                    session.lastFavoritesMs = now
                }
            }

            val enrichedQueue = session.mapQueueItems(session.cachedQueue)
            val enrichedFavorites = session.cachedFavorites?.map {
                Favorite(id = it.id, title = it.title, artUrl = it.albumArtUri)
            } ?: emptyList()
            val resolvedQuickPlay = QuickPlayPolicy.resolve(enrichedFavorites, quickPlayPicks)
            val currentForEnrichment = statePublisher.current
            if (session.artworkVersionFor(currentForEnrichment) != artworkVersion) {
                return currentForEnrichment
            }
            val enrichedCapabilities = WidgetStateMapper.capabilitiesFor(
                connectionMode = session.activeConnectionMode,
                track = currentForEnrichment.currentTrack,
                currentSource = currentSource,
                hasQueue = enrichedQueue.isNotEmpty(),
                hasFavorites = enrichedFavorites.isNotEmpty(),
                hasLocalGrouping = session.cachedZoneGroups != null
            )
            val enrichmentChanged = enrichedQueue != currentForEnrichment.queue ||
                enrichedFavorites != currentForEnrichment.favorites ||
                resolvedQuickPlay != currentForEnrichment.quickPlay ||
                enrichedCapabilities != currentForEnrichment.capabilities
            if (enrichmentChanged &&
                statePublisher.isFieldUnchanged(enrichmentSnapshot, WidgetStateRevisionPolicy.Field.ENRICHMENT)
            ) {
                state = currentForEnrichment.copy(
                    queue = enrichedQueue,
                    favorites = enrichedFavorites,
                    quickPlay = resolvedQuickPlay,
                    capabilities = enrichedCapabilities
                )
                statePublisher.publish(state, setOf(WidgetStateRevisionPolicy.Field.ENRICHMENT))
            }
        }

        if (!session.isPollTargetCurrent(targetGeneration, targetZoneId, ip)) return null

        artworkPipeline.enrichArtworkAndPublish(
            artUrl = state.currentTrack.artUrl,
            artworkVersion = artworkVersion,
            speakerIp = ip,
            enrichmentSnapshot = enrichmentSnapshot,
            isStillCurrent = { session.isPollTargetCurrent(targetGeneration, targetZoneId, ip) }
        )

        // Probe non-active speakers AFTER fast state publication.
        val updatedOffline = detectOfflineSpeakers()
        if (updatedOffline != statePublisher.current.offlineSpeakerIds &&
            session.isPollTargetCurrent(targetGeneration, targetZoneId, ip)
        ) {
            statePublisher.update(setOf(WidgetStateRevisionPolicy.Field.STATUS)) { current ->
                current.copy(offlineSpeakerIds = updatedOffline)
            }
        }

        session.cacheConnection(session.activeConnectionMode)
        return statePublisher.current
    }

    suspend fun pollCloud(): SonosWidgetState? {
        val targetGeneration = session.roomTargetGeneration
        val pollStartedAtMs = environment.nowMs()
        val pollSnapshot = statePublisher.snapshot()
        if (pollStartedAtMs < session.rateLimitedUntilMs) {
            Log.d(TAG, "Cloud poll skipped — rate limited until ${session.rateLimitedUntilMs}")
            return statePublisher.current
        }

        val cloudState = cloud.getPlaybackStatus()
        if (targetGeneration != session.roomTargetGeneration) return null
        if (cloudState == null) {
            if (cloud.isRateLimited) {
                Log.w(TAG, "Cloud API rate limited — backing off for ${RepositorySessionState.RATE_LIMIT_BACKOFF_MS}ms")
                session.rateLimitedUntilMs = environment.nowMs() + RepositorySessionState.RATE_LIMIT_BACKOFF_MS
                statePublisher.update(setOf(WidgetStateRevisionPolicy.Field.STATUS)) { current ->
                    current.copy(isRateLimited = true, errorMessage = null)
                }
                return statePublisher.current
            }
            Log.w(TAG, "Cloud poll failed")
            return statePublisher.current
        }

        session.rateLimitedUntilMs = 0L
        session.activeZoneId = cloudState.activeZone.id.ifBlank { null }
        val artworkVersion = session.artworkVersionFor(cloudState)
        val successState = cloudState.copy(
            artworkVersion = artworkVersion.takeIf { it == artworkPipeline.publishedArtworkVersion },
            lastEssentialRefreshMs = pollStartedAtMs,
            isContentStale = false,
            isRateLimited = false,
            isOffline = false,
            isReconnecting = false,
            isUpdating = false,
            errorMessage = session.expiredErrorMessage(statePublisher.current.errorMessage)
        )

        session.cacheConnection(ConnectionMode.CLOUD)

        val displayState = session.applyOptimisticOverrides(successState)
        if (targetGeneration != session.roomTargetGeneration) return null
        statePublisher.publishPoll(displayState, pollSnapshot)
        retireConfirmedUnknownCommands(pollStartedAtMs)

        val enrichmentSnapshot = statePublisher.snapshot()
        artworkPipeline.enrichArtworkAndPublish(
            artUrl = displayState.currentTrack.artUrl,
            artworkVersion = artworkVersion,
            speakerIp = null,
            enrichmentSnapshot = enrichmentSnapshot,
            isStillCurrent = {
                targetGeneration == session.roomTargetGeneration &&
                    session.activeConnectionMode == ConnectionMode.CLOUD
            }
        )
        return statePublisher.current
    }

    suspend fun detectOfflineSpeakers(): Set<String> {
        val now = environment.nowMs()
        if (now - session.lastOfflineCheckMs < RepositorySessionState.OFFLINE_CHECK_INTERVAL_MS) {
            return session.cachedOfflineSpeakers
        }

        val groups = session.cachedZoneGroups ?: return emptySet()
        val activeIp = session.activeSpeakerIp ?: return emptySet()

        val membersToProbe = groups.flatMap { it.members }
            .filter { it.ip != activeIp && it.ip != "0.0.0.0" }

        val offline = coroutineScope {
            membersToProbe.map { member ->
                async(Dispatchers.IO) {
                    val reachable = reachabilityProbe.isReachable(member.ip, member.port)
                    if (!reachable) member.uuid else null
                }
            }.awaitAll().filterNotNull().toSet()
        }

        session.cachedOfflineSpeakers = offline
        session.lastOfflineCheckMs = now
        return offline
    }

    suspend fun handleLocalFailure(): SonosWidgetState? {
        session.activeSpeakerIp = null
        session.activeConnectionMode = ConnectionMode.DISCONNECTED

        if (!session.localRecoveryAttempted) {
            session.localRecoveryAttempted = true
            if (discoveryEngine.tryLocalDiscovery()) {
                Log.d(TAG, "Recovered local connection via re-discovery after IP failure")
                return pollLocal()
            }
        }

        if (discoveryEngine.tryCloudFallback()) {
            Log.d(TAG, "Switched to cloud after local failure")
            return statePublisher.current
        }

        pushDisconnectedState()
        return statePublisher.current
    }

    suspend fun pushDisconnectedState() {
        val isFullyOffline = !cloud.isLoggedIn || session.activeConnectionMode == ConnectionMode.DISCONNECTED

        val lastKnown = statePublisher.current
        val state = lastKnown.copy(
            connectionMode = ConnectionMode.DISCONNECTED,
            isReconnecting = !isFullyOffline,
            isOffline = isFullyOffline,
            isRateLimited = false,
            isUpdating = false,
            showPermissionHint = session.permissionHintShown && !local.hasLocalNetworkPermission(),
            errorMessage = session.expiredErrorMessage(lastKnown.errorMessage),
            lastUpdatedMs = environment.nowMs()
        )
        statePublisher.publish(state)
        environment.scheduleWifiReconnect()
    }

    suspend fun retireConfirmedUnknownCommands(pollStartedAtMs: Long) {
        statePublisher.retirePendingOperations {
            it.type == WidgetOperationType.COMMAND &&
                it.phase == WidgetOperationPhase.UNKNOWN &&
                it.startedAtMs <= pollStartedAtMs
        }
    }

    suspend fun refreshQuickPlay() {
        val picks = preferences.getQuickPlayPicks()
        session.cachedQuickPlayPicks = picks
        val current = statePublisher.current
        val quickPlay = QuickPlayPolicy.resolve(current.favorites, picks)
        if (quickPlay == current.quickPlay) return
        statePublisher.update(setOf(WidgetStateRevisionPolicy.Field.ENRICHMENT)) { latest ->
            latest.copy(quickPlay = QuickPlayPolicy.resolve(latest.favorites, picks))
        }
    }
}
