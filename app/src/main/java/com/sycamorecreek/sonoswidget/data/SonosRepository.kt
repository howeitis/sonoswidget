package com.sycamorecreek.sonoswidget.data

import android.content.Context
import android.util.Log
import com.sycamorecreek.sonoswidget.app.SonosApplication
import com.sycamorecreek.sonoswidget.service.WidgetStateMapper
import com.sycamorecreek.sonoswidget.service.WidgetStateStore
import com.sycamorecreek.sonoswidget.sonos.awaitResponse
import com.sycamorecreek.sonoswidget.sonos.cloud.CloudSonosController
import com.sycamorecreek.sonoswidget.sonos.cloud.SonosOAuthManager
import com.sycamorecreek.sonoswidget.sonos.cloud.TokenStore
import com.sycamorecreek.sonoswidget.sonos.local.CommandTransportOutcome
import com.sycamorecreek.sonoswidget.sonos.local.LocalSonosController
import com.sycamorecreek.sonoswidget.widget.ConnectionMode
import com.sycamorecreek.sonoswidget.widget.PendingWidgetOperation
import com.sycamorecreek.sonoswidget.widget.PlaybackState
import com.sycamorecreek.sonoswidget.widget.RepeatMode
import com.sycamorecreek.sonoswidget.widget.SonosWidgetState
import com.sycamorecreek.sonoswidget.widget.WidgetOperationPhase
import com.sycamorecreek.sonoswidget.widget.WidgetOperationType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single source of truth for Sonos state and control across the app.
 *
 * Delegates discovery, polling, artwork/palette caching, and grouping to
 * focused, JVM-testable collaborators ([SonosDiscoveryEngine],
 * [SonosPollCoordinator], [ArtworkPipeline], [GroupingCoordinator]) sharing
 * one [RepositorySessionState] and publishing exclusively through
 * [WidgetStatePublisher].
 */
class SonosRepository internal constructor(
    private val local: LocalSonosTransport,
    private val cloud: CloudSonosTransport,
    private val preferences: SonosPreferencesStore,
    private val artworkStore: ArtworkStore,
    private val reachabilityProbe: SpeakerReachabilityProbe,
    private val environment: RepositoryEnvironment,
    private val statePublisher: WidgetStatePublisher,
    private val onSignOutOAuth: () -> Unit,
    private val rawOAuthManager: SonosOAuthManager? = null,
    private val rawPreferences: SonosPreferences? = null,
    private val groupingSettleDelayMs: Long = GroupingCoordinator.DEFAULT_SETTLE_DELAY_MS,
    private val volumeIntentScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
) {

    companion object {
        private const val TAG = "SonosRepository"

        @Volatile
        private var instance: SonosRepository? = null

        internal fun create(
            context: Context,
            controller: LocalSonosController,
            preferences: SonosPreferences,
            oAuthManager: SonosOAuthManager,
            cloudController: CloudSonosController,
            probeClient: OkHttpClient
        ): SonosRepository {
            val appContext = context.applicationContext
            val probe = SpeakerReachabilityProbe { ip, port ->
                probeHttpSpeakerReachable(probeClient, ip, port)
            }
            return SonosRepository(
                local = AndroidLocalSonosTransport(appContext, controller),
                cloud = AndroidCloudSonosTransport(cloudController),
                preferences = AndroidSonosPreferencesStore(preferences),
                artworkStore = AndroidArtworkStore(appContext),
                reachabilityProbe = probe,
                environment = AndroidRepositoryEnvironment(appContext),
                statePublisher = WidgetStatePublisher(SonosWidgetState()) { published ->
                    WidgetStateStore.pushState(appContext, published)
                },
                onSignOutOAuth = { oAuthManager.logout() },
                rawOAuthManager = oAuthManager,
                rawPreferences = preferences
            ).also { instance = it }
        }

        fun getInstance(context: Context): SonosRepository {
            SonosApplication.containerFrom(context)?.let { return it.repository }
            return instance ?: synchronized(this) {
                instance ?: run {
                    val appContext = context.applicationContext
                    val tokenStore = TokenStore(appContext)
                    val oauth = SonosOAuthManager(tokenStore)
                    val probe = OkHttpClient.Builder()
                        .connectTimeout(1500, TimeUnit.MILLISECONDS)
                        .readTimeout(1500, TimeUnit.MILLISECONDS)
                        .build()
                    create(
                        context = appContext,
                        controller = LocalSonosController(),
                        preferences = SonosPreferences(appContext),
                        oAuthManager = oauth,
                        cloudController = CloudSonosController(oauth),
                        probeClient = probe
                    )
                }
            }
        }

        private suspend fun probeHttpSpeakerReachable(
            client: OkHttpClient,
            ip: String,
            port: Int
        ): Boolean = withContext(Dispatchers.IO) {
            try {
                val request = Request.Builder()
                    .url("http://$ip:$port/xml/device_description.xml")
                    .head()
                    .build()
                client.newCall(request).awaitResponse().use { it.isSuccessful }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }
    }

    internal val session = RepositorySessionState(nowMs = { environment.nowMs() })

    private val volumeIntents = VolumeIntentCoordinator()
    /** One shared refresh gate for service, workers, companion, and widget taps. */
    private val refreshMutex = Mutex()
    /** A request received mid-refresh earns one immediate follow-up cycle. */
    private val refreshRequested = AtomicBoolean(false)

    private val artworkPipeline = ArtworkPipeline(
        artworkStore = artworkStore,
        session = session,
        statePublisher = statePublisher
    )

    private val discoveryEngine: SonosDiscoveryEngine = SonosDiscoveryEngine(
        local = local,
        cloud = cloud,
        preferences = preferences,
        session = session,
        statePublisher = statePublisher,
        artworkPipeline = artworkPipeline,
        environment = environment,
        onDiscardVolumeIntent = { discardVolumeIntentForRoomChange() },
        onRetireConfirmedUnknown = { startedAt -> retireConfirmedUnknownCommands(startedAt) }
    )

    private val pollCoordinator: SonosPollCoordinator = SonosPollCoordinator(
        local = local,
        cloud = cloud,
        preferences = preferences,
        session = session,
        statePublisher = statePublisher,
        discoveryEngine = discoveryEngine,
        artworkPipeline = artworkPipeline,
        reachabilityProbe = reachabilityProbe,
        environment = environment
    )

    private val groupingCoordinator = GroupingCoordinator(
        local = local,
        session = session,
        statePublisher = statePublisher,
        environment = environment,
        canExecute = ::canExecute,
        pollAndWait = { pollAndWait() },
        pushErrorMessage = ::pushErrorMessage,
        settleDelayMs = groupingSettleDelayMs
    )

    // ──────────────────────────────────────────────
    // Public state & configuration accessors
    // ──────────────────────────────────────────────

    val oAuthManager: SonosOAuthManager
        get() = checkNotNull(rawOAuthManager) { "oAuthManager unavailable in test harness" }

    val sonosPreferences: SonosPreferences
        get() = checkNotNull(rawPreferences) { "sonosPreferences unavailable in test harness" }

    val isCloudAvailable: Boolean get() = cloud.isLoggedIn

    val widgetState: StateFlow<SonosWidgetState> = statePublisher.state

    /** Whether we have a speaker target (local) or valid cloud session. */
    val isConnected: Boolean get() = session.isConnected

    val currentPlaybackState: PlaybackState get() = widgetState.value.playbackState

    /** Active local coordinator IP when connected via LAN, or null in cloud/disconnected modes. */
    val activeSpeakerIp: String? get() = session.activeSpeakerIp

    /** Active local coordinator port (default 1400). */
    val activeSpeakerPort: Int get() = session.activeSpeakerPort

    val activeConnectionMode: ConnectionMode get() = session.activeConnectionMode

    suspend fun signOutCloud() {
        onSignOutOAuth()
        cloud.clearCache()
        if (session.activeConnectionMode == ConnectionMode.CLOUD) {
            session.activeConnectionMode = ConnectionMode.DISCONNECTED
            session.lastConnectionValidMs = 0L
            session.activeZoneId = null
            pollCoordinator.pushDisconnectedState()
        }
    }

    // ──────────────────────────────────────────────
    // Discovery & polling
    // ──────────────────────────────────────────────

    fun hasLocalNetworkPermission(): Boolean = local.hasLocalNetworkPermission()

    /** Reconnects to the saved speaker only after [SavedSpeakerTargetPolicy] validates identity. */
    suspend fun restoreFromPreferences(): Boolean = discoveryEngine.trySavedSpeaker()

    suspend fun discoverAndConnect(): Boolean = discoveryEngine.discoverAndConnect()

    suspend fun pollAndUpdate(): SonosWidgetState? {
        if (!refreshMutex.tryLock()) {
            refreshRequested.set(true)
            Log.d(TAG, "Refresh request coalesced; one follow-up reconciliation is queued")
            return widgetState.value
        }
        var result: SonosWidgetState?
        try {
            do {
                refreshRequested.set(false)
                result = pollAndUpdateLocked()
            } while (refreshRequested.getAndSet(false))
            return result
        } finally {
            refreshMutex.unlock()
        }
    }

    private suspend fun pollAndWait(): SonosWidgetState? {
        pollAndUpdate()
        refreshMutex.withLock {}
        return widgetState.value
    }

    private suspend fun pollAndUpdateLocked(): SonosWidgetState? {
        session.localRecoveryAttempted = false

        if (!session.isConnectionCached() && session.activeSpeakerIp == null) {
            if (!discoveryEngine.discoverAndConnect()) {
                pollCoordinator.pushDisconnectedState()
                return widgetState.value
            }
        }

        val findPlaying = session.findPlayingRequested.getAndSet(false)
        return when (session.activeConnectionMode) {
            ConnectionMode.CLOUD -> pollCoordinator.pollCloud()
            else -> pollCoordinator.pollLocal(findPlaying)
        }
    }

    suspend fun probeSpeakerReachable(ip: String, port: Int = 1400): Boolean =
        reachabilityProbe.isReachable(ip, port)

    suspend fun pushDisconnectedState() = pollCoordinator.pushDisconnectedState()

    // ──────────────────────────────────────────────
    // Playback & transport controls
    // ──────────────────────────────────────────────

    suspend fun play(): Boolean {
        if (!canExecute(widgetState.value.capabilities.canPlayPause, "play")) return false
        return routeCommand(
            local = { ip, port -> local.playOutcome(ip, port) },
            cloud = { cloud.play() }
        ).isAcknowledged
    }

    suspend fun pause(): Boolean {
        if (!canExecute(widgetState.value.capabilities.canPlayPause, "pause")) return false
        return routeCommand(
            local = { ip, port -> local.pauseOutcome(ip, port) },
            cloud = { cloud.pause() }
        ).isAcknowledged
    }

    suspend fun togglePlayPause(): Boolean {
        if (!canExecute(widgetState.value.capabilities.canPlayPause, "play/pause")) return false
        val base = widgetState.value
        val target = if (base.playbackState == PlaybackState.PLAYING) {
            PlaybackState.PAUSED
        } else {
            PlaybackState.PLAYING
        }
        val ownership = applyOptimisticPlayback(target)
        val outcome = if (target == PlaybackState.PAUSED) {
            routeCommand({ ip, port -> local.pauseOutcome(ip, port) }, { cloud.pause() })
        } else {
            routeCommand({ ip, port -> local.playOutcome(ip, port) }, { cloud.play() })
        }
        if (outcome == CommandOutcome.DEFINITE_FAILURE) revertPlaybackOptimism(base.playbackState, ownership)
        return outcome.isAcknowledged
    }

    suspend fun next(): Boolean {
        if (!canExecute(widgetState.value.capabilities.canNext, "next")) return false
        val base = widgetState.value.playbackState
        val ownership = applyOptimisticPlayback(PlaybackState.PLAYING)
        val outcome = routeCommand(
            local = { ip, port -> local.nextOutcome(ip, port) },
            cloud = { cloud.next() }
        )
        if (outcome == CommandOutcome.DEFINITE_FAILURE) revertPlaybackOptimism(base, ownership)
        return outcome.isAcknowledged
    }

    suspend fun previous(): Boolean {
        if (!canExecute(widgetState.value.capabilities.canPrevious, "previous")) return false
        val base = widgetState.value.playbackState
        val ownership = applyOptimisticPlayback(PlaybackState.PLAYING)
        val outcome = routeCommand(
            local = { ip, port -> local.previousOutcome(ip, port) },
            cloud = { cloud.previous() }
        )
        if (outcome == CommandOutcome.DEFINITE_FAILURE) revertPlaybackOptimism(base, ownership)
        return outcome.isAcknowledged
    }

    suspend fun seek(positionMs: Long): Boolean {
        if (!canExecute(widgetState.value.capabilities.canSeek, "seek")) return false
        return routeCommand(
            local = { ip, port -> local.seekOutcome(ip, port, positionMs) },
            cloud = { false }
        ).isAcknowledged
    }

    // ──────────────────────────────────────────────
    // Volume & mute
    // ──────────────────────────────────────────────

    suspend fun setVolume(volume: Int): Boolean {
        if (!canExecute(widgetState.value.capabilities.canChangeVolume, "change volume")) return false
        val base = widgetState.value.volume
        val ownership = applyOptimisticVolume(volume.coerceIn(0, 100))
        val outcome = sendVolumeCommand(volume)
        if (outcome == CommandOutcome.DEFINITE_FAILURE) {
            if (session.optimisticVolumeOwnership === ownership) session.optimisticVolume = null
            revertVolumeOptimism(base, ownership)
        }
        return outcome.isAcknowledged
    }

    suspend fun adjustVolume(delta: Int): Boolean {
        if (!canExecute(widgetState.value.capabilities.canChangeVolume, "adjust volume")) return false
        val targetId = session.activeZoneId ?: widgetState.value.activeZone.id.ifBlank { null } ?: return false
        val target = volumeIntents.accumulate(
            delta = delta,
            targetId = targetId,
            displayedVolume = session.optimisticVolume ?: widgetState.value.volume,
            acknowledgedVolume = widgetState.value.volume
        )
        applyOptimisticVolume(target)
        if (volumeIntents.claimDrain()) {
            volumeIntentScope.launch { drainVolumeIntents() }
        }
        return true
    }

    private suspend fun drainVolumeIntents() {
        while (true) {
            val next = volumeIntents.takeNext() ?: return
            val currentTargetId = session.activeZoneId ?: widgetState.value.activeZone.id.ifBlank { null }

            if (!isVolumeIntentCurrent(next.targetId, currentTargetId)) continue
            when (sendVolumeCommand(next.volume)) {
                CommandOutcome.ACKNOWLEDGED -> volumeIntents.onAcknowledged(next.volume)
                CommandOutcome.DEFINITE_FAILURE -> {
                    val latestTargetId = session.activeZoneId ?: widgetState.value.activeZone.id.ifBlank { null }
                    val restore = volumeIntents.restoreAfterFailure(next.targetId, latestTargetId)
                    if (restore != null) {
                        session.optimisticVolume = null
                        revertVolumeOptimism(restore)
                    }
                }
                CommandOutcome.UNKNOWN -> Unit
            }
        }
    }

    private suspend fun sendVolumeCommand(volume: Int): CommandOutcome = routeCommand(
        local = { ip, port ->
            if (session.isActiveGroupGrouped()) local.setGroupVolumeOutcome(ip, port, volume)
            else local.setVolumeOutcome(ip, port, volume)
        },
        cloud = { cloud.setVolume(volume) }
    )

    suspend fun setMute(muted: Boolean): Boolean {
        if (!canExecute(widgetState.value.capabilities.canMute, "mute")) return false
        val base = widgetState.value.volumeMuted
        session.cachedMuted = muted
        session.muteDirty = true
        val ownership = statePublisher.claim(setOf(WidgetStateRevisionPolicy.Field.MUTE))
        session.optimisticMuteOwnership = ownership
        statePublisher.update(
            setOf(WidgetStateRevisionPolicy.Field.MUTE),
            ownership
        ) { current -> current.copy(volumeMuted = muted) }

        val outcome = routeCommand(
            local = { ip, port ->
                if (session.isActiveGroupGrouped()) local.setGroupMuteOutcome(ip, port, muted)
                else local.setMuteOutcome(ip, port, muted)
            },
            cloud = { false }
        )
        if (outcome == CommandOutcome.DEFINITE_FAILURE) {
            if (session.optimisticMuteOwnership === ownership) {
                session.optimisticMuteOwnership = null
                session.cachedMuted = base
                statePublisher.update(
                    setOf(WidgetStateRevisionPolicy.Field.MUTE),
                    ownership
                ) { current -> current.copy(volumeMuted = base) }
            }
        }
        return outcome.isAcknowledged
    }

    // ──────────────────────────────────────────────
    // Room switching, shuffle/repeat, queue, favorites & grouping
    // ──────────────────────────────────────────────

    suspend fun switchZone(zoneId: String): Boolean {
        if (session.activeConnectionMode == ConnectionMode.CLOUD) {
            discardVolumeIntentForRoomChange()
            session.discardRoomScopedOptimism()
            val generation = ++session.roomTargetGeneration
            session.activeZoneId = zoneId
            val targetName = widgetState.value.zones.find { it.id == zoneId }?.displayName.orEmpty()
            val operationId = publishSwitchingRoom(zoneId, targetName, generation)
            return try {
                cloud.setActiveGroup(zoneId)
                val updated = pollAndWait()
                generation == session.roomTargetGeneration &&
                    updated != null &&
                    updated.connectionMode == ConnectionMode.CLOUD
            } finally {
                withContext(NonCancellable) {
                    statePublisher.retirePendingOperation(operationId)
                }
            }
        }

        val groups = session.cachedZoneGroups ?: return false
        for (group in groups) {
            val member = group.members.find { it.uuid == zoneId }
            if (member != null) {
                discardVolumeIntentForRoomChange()
                session.discardRoomScopedOptimism()
                val coordinator = group.members.find { it.isCoordinator } ?: member
                val generation = ++session.roomTargetGeneration
                session.activeSpeakerIp = coordinator.ip
                session.activeSpeakerPort = coordinator.port
                session.activeZoneId = coordinator.uuid
                val operationId = publishSwitchingRoom(coordinator.uuid, coordinator.zoneName, generation)
                return try {
                    preferences.saveActiveSpeaker(
                        coordinator.uuid,
                        coordinator.zoneName,
                        coordinator.ip,
                        coordinator.port
                    )
                    Log.d(TAG, "Switched zone to: ${coordinator.zoneName} @ ${coordinator.ip}")
                    session.stoppedSinceMs = 0L
                    pollAndWait()
                    generation == session.roomTargetGeneration
                } finally {
                    withContext(NonCancellable) {
                        statePublisher.retirePendingOperation(operationId)
                    }
                }
            }
        }

        Log.w(TAG, "Zone $zoneId not found in cached topology")
        return false
    }

    private suspend fun publishSwitchingRoom(
        zoneId: String,
        zoneName: String,
        generation: Long
    ): String {
        session.clearRoomScopedCaches(clearFavorites = true)
        val operationId = session.nextOperationId("room-$generation")
        val operation = PendingWidgetOperation(
            id = operationId,
            type = WidgetOperationType.SWITCHING_ROOM,
            targetId = zoneId,
            affectedField = "room",
            startedAtMs = environment.nowMs()
        )
        statePublisher.update(WidgetStateRevisionPolicy.Field.entries.toSet()) { current ->
            current.copy(
                activeZone = current.zones.find { it.id == zoneId }
                    ?: current.activeZone.copy(id = zoneId, displayName = zoneName),
                currentTrack = current.currentTrack.copy(
                    name = "", artist = "", album = "", artUrl = null,
                    durationMs = 0L, elapsedMs = 0L
                ),
                currentSource = "",
                queue = emptyList(),
                favorites = emptyList(),
                quickPlay = emptyList(),
                artworkVersion = null,
                pendingOperations = listOf(operation),
                isContentStale = true,
                errorMessage = null
            )
        }
        return operationId
    }

    suspend fun toggleShuffle(): Boolean {
        if (!canExecute(widgetState.value.capabilities.canShuffle, "shuffle")) return false
        val current = widgetState.value
        val newShuffle = !current.shuffleEnabled

        if (session.activeConnectionMode == ConnectionMode.CLOUD) {
            val ok = cloud.setShuffle(newShuffle)
            if (ok) pollCoordinator.pollCloud()
            return ok
        }

        val playMode = WidgetStateMapper.buildPlayMode(newShuffle, current.repeatMode)
        return executeLocalAndPoll { ip, port -> local.setPlayMode(ip, port, playMode) }
    }

    suspend fun cycleRepeatMode(): Boolean {
        if (!canExecute(widgetState.value.capabilities.canRepeat, "repeat")) return false
        val current = widgetState.value
        val newRepeat = when (current.repeatMode) {
            RepeatMode.NONE -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.NONE
        }

        if (session.activeConnectionMode == ConnectionMode.CLOUD) {
            val ok = cloud.setRepeat(newRepeat)
            if (ok) pollCoordinator.pollCloud()
            return ok
        }

        val playMode = WidgetStateMapper.buildPlayMode(current.shuffleEnabled, newRepeat)
        return executeLocalAndPoll { ip, port -> local.setPlayMode(ip, port, playMode) }
    }

    suspend fun playQueueItem(trackNr: Int): Boolean {
        if (!canExecute(widgetState.value.capabilities.canViewQueue, "play queue item")) return false
        return executeLocalAndPoll { ip, port -> local.seekToTrack(ip, port, trackNr) }
    }

    suspend fun playFavorite(favoriteId: String, favoriteTitle: String? = null): Boolean {
        if (!canExecute(widgetState.value.capabilities.canPlayFavorites, "play favorite")) return false
        val fav = session.cachedFavorites?.let { cached ->
            if (favoriteTitle.isNullOrBlank()) {
                cached.find { it.id == favoriteId }
            } else {
                cached.find { it.id == favoriteId && it.title == favoriteTitle }
                    ?: cached.find { it.title.equals(favoriteTitle, ignoreCase = true) }
            }
        }
        if (fav == null) {
            Log.w(TAG, "Favorite '$favoriteId' not found in cache")
            return false
        }
        val coordinatorUuid = session.cachedZoneGroups
            ?.find { group -> group.members.any { it.uuid == session.activeZoneId } }
            ?.coordinatorId
            ?: session.activeZoneId
        val operationId = session.nextOperationId("favorite")
        statePublisher.addPendingOperation(
            PendingWidgetOperation(
                id = operationId,
                type = WidgetOperationType.LOADING_FAVORITE,
                targetId = coordinatorUuid.orEmpty(),
                affectedField = "favorite",
                startedAtMs = environment.nowMs()
            )
        )
        return try {
            executeLocalAndPoll("Couldn't start ${fav.title}", waitForReconcile = true) { ip, port ->
                local.playFavorite(ip, port, fav.uri, fav.metadata, coordinatorUuid)
            }
        } finally {
            withContext(NonCancellable) {
                statePublisher.retirePendingOperation(operationId)
            }
        }
    }

    suspend fun prepareForFavorite() {
        if (isConnected && session.cachedFavorites != null &&
            widgetState.value.connectionMode != ConnectionMode.DISCONNECTED
        ) {
            return
        }
        pollAndWait()
    }

    suspend fun findPlayingNow(): SonosWidgetState? {
        session.findPlayingRequested.set(true)
        return pollAndUpdate()
    }

    suspend fun refreshQuickPlay() = pollCoordinator.refreshQuickPlay()

    suspend fun applyGroupingDraft(
        selectedSpeakerIds: Set<String>,
        expectedTargetId: String
    ): Boolean = groupingCoordinator.applyGroupingDraft(selectedSpeakerIds, expectedTargetId)

    // ──────────────────────────────────────────────
    // Optimistic UI & command routing internals
    // ──────────────────────────────────────────────

    private suspend fun discardVolumeIntentForRoomChange() {
        volumeIntents.discardForRoomChange()
        session.optimisticVolume = null
    }

    private suspend fun applyOptimisticPlayback(target: PlaybackState): WidgetStateRevisionPolicy.Ownership {
        session.optimisticPlayback = target
        session.optimisticPlaybackUntilMs = environment.nowMs() + RepositorySessionState.OPTIMISTIC_HOLD_MS
        val ownership = statePublisher.claim(setOf(WidgetStateRevisionPolicy.Field.PLAYBACK))
        session.optimisticPlaybackOwnership = ownership
        statePublisher.update(
            setOf(WidgetStateRevisionPolicy.Field.PLAYBACK),
            ownership
        ) { current -> current.copy(playbackState = target) }
        return ownership
    }

    private suspend fun revertPlaybackOptimism(
        base: PlaybackState,
        ownership: WidgetStateRevisionPolicy.Ownership
    ) {
        if (session.optimisticPlaybackOwnership === ownership) {
            session.optimisticPlayback = null
            session.optimisticPlaybackOwnership = null
        }
        statePublisher.update(
            setOf(WidgetStateRevisionPolicy.Field.PLAYBACK),
            ownership
        ) { current -> current.copy(playbackState = base) }
    }

    private suspend fun applyOptimisticVolume(target: Int): WidgetStateRevisionPolicy.Ownership {
        session.optimisticVolume = target
        session.optimisticVolumeUntilMs = environment.nowMs() + RepositorySessionState.OPTIMISTIC_HOLD_MS
        val ownership = statePublisher.claim(setOf(WidgetStateRevisionPolicy.Field.VOLUME))
        session.optimisticVolumeOwnership = ownership
        statePublisher.update(
            setOf(WidgetStateRevisionPolicy.Field.VOLUME),
            ownership
        ) { current -> current.copy(volume = target) }
        return ownership
    }

    private suspend fun revertVolumeOptimism(
        base: Int,
        ownership: WidgetStateRevisionPolicy.Ownership? = session.optimisticVolumeOwnership
    ) {
        if (ownership != null && session.optimisticVolumeOwnership === ownership) {
            session.optimisticVolumeOwnership = null
        }
        if (ownership != null) {
            statePublisher.update(
                setOf(WidgetStateRevisionPolicy.Field.VOLUME),
                ownership
            ) { current -> current.copy(volume = base) }
        }
    }

    private enum class CommandOutcome {
        ACKNOWLEDGED,
        DEFINITE_FAILURE,
        UNKNOWN;

        val isAcknowledged: Boolean get() = this == ACKNOWLEDGED
    }

    private suspend fun routeCommand(
        local: suspend (ip: String, port: Int) -> CommandTransportOutcome,
        cloud: suspend () -> Boolean
    ): CommandOutcome {
        val commandStartedAtMs = environment.elapsedRealtimeMs()

        val result = try {
            withTimeoutOrNull(RepositorySessionState.COMMAND_TIMEOUT_MS) {
                if (session.activeConnectionMode == ConnectionMode.CLOUD) {
                    if (cloud()) CommandTransportOutcome.ACKNOWLEDGED
                    else CommandTransportOutcome.REJECTED
                } else {
                    executeLocalCommand(local)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Command failed with exception", e)
            null
        }

        if (result == null || result == CommandTransportOutcome.UNKNOWN) {
            recordUnknownCommand()
            pushErrorMessage("Couldn't confirm command")
            return CommandOutcome.UNKNOWN
        }

        if (result == CommandTransportOutcome.REJECTED) {
            pushErrorMessage("Command failed")
            return CommandOutcome.DEFINITE_FAILURE
        }

        Log.d(
            TAG,
            "Command acknowledged in ${environment.elapsedRealtimeMs() - commandStartedAtMs}ms; starting reconciliation"
        )

        try {
            pollAndUpdate()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Command acknowledged; reconciliation will retry on the next poll", e)
        }
        return CommandOutcome.ACKNOWLEDGED
    }

    private suspend fun recordUnknownCommand() {
        statePublisher.addPendingOperation(
            PendingWidgetOperation(
                id = session.nextOperationId("unknown"),
                type = WidgetOperationType.COMMAND,
                targetId = session.activeZoneId.orEmpty(),
                affectedField = "command",
                startedAtMs = environment.nowMs(),
                phase = WidgetOperationPhase.UNKNOWN
            )
        )
    }

    private suspend fun retireConfirmedUnknownCommands(pollStartedAtMs: Long) {
        pollCoordinator.retireConfirmedUnknownCommands(pollStartedAtMs)
    }

    private suspend fun pushErrorMessage(message: String) {
        session.errorBannerExpiresMs = environment.nowMs() + RepositorySessionState.ERROR_BANNER_DISMISS_MS
        statePublisher.update(setOf(WidgetStateRevisionPolicy.Field.STATUS)) { current ->
            current.copy(errorMessage = message)
        }
    }

    private fun canExecute(supported: Boolean, action: String): Boolean {
        if (!supported) Log.w(TAG, "Ignoring unsupported $action action for current state")
        return supported
    }

    private suspend fun executeLocalCommand(
        command: suspend (ip: String, port: Int) -> CommandTransportOutcome
    ): CommandTransportOutcome {
        val ip = session.activeSpeakerIp
        if (ip == null) {
            Log.w(TAG, "No active speaker — command ignored")
            return CommandTransportOutcome.REJECTED
        }
        return command(ip, session.activeSpeakerPort)
    }

    private suspend fun executeLocalAndPoll(
        failureMessage: String = "Command failed",
        waitForReconcile: Boolean = false,
        command: suspend (ip: String, port: Int) -> Boolean
    ): Boolean {
        val ip = session.activeSpeakerIp
        val port = session.activeSpeakerPort
        if (ip == null) {
            Log.w(TAG, "No active speaker — command ignored")
            return false
        }

        val success = command(ip, port)
        if (success) {
            if (waitForReconcile) pollAndWait() else pollAndUpdate()
        } else {
            pushErrorMessage(failureMessage)
        }
        return success
    }
}

/** Pure guard used before and after every suspending grouping step. */
internal fun isGroupingTargetCurrent(
    expectedTargetId: String,
    currentTargetId: String?,
    expectedGeneration: Long,
    currentGeneration: Long
): Boolean = expectedTargetId == currentTargetId && expectedGeneration == currentGeneration

/** Pure volume-intent rules used by the coalescing command drain. */
internal fun nextVolumeIntent(current: Int, delta: Int): Int = (current + delta).coerceIn(0, 100)

internal fun isVolumeIntentCurrent(expectedTargetId: String, currentTargetId: String?): Boolean =
    expectedTargetId == currentTargetId
