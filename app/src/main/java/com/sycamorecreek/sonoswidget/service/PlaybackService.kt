package com.sycamorecreek.sonoswidget.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.sycamorecreek.sonoswidget.R
import com.sycamorecreek.sonoswidget.app.SonosApplication
import com.sycamorecreek.sonoswidget.app.SonosCompanionActivity
import com.sycamorecreek.sonoswidget.data.SonosRepository
import com.sycamorecreek.sonoswidget.sonos.local.SonosGenaSubscriber
import com.sycamorecreek.sonoswidget.widget.ConnectionMode
import com.sycamorecreek.sonoswidget.widget.PlaybackState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/**
 * Foreground service that polls a Sonos speaker for playback state
 * and pushes updates to the Glance widget.
 *
 * Delegates all Sonos interaction to [SonosRepository], which is the
 * single source of truth for speaker state and control commands.
 *
 * Lifecycle per PRD §12.1:
 *   - Started by [SonosWidgetReceiver] when the first widget is placed,
 *     or re-launched by any [WidgetActions] callback when the user taps a control
 *   - Runs a coroutine-based polling loop with adaptive intervals
 *   - **Self-stops after 5 minutes of idle** (STOPPED state with no user interaction)
 *   - On idle teardown, schedules [WidgetRefreshWorker] for 15-minute periodic fallback
 *   - Stopped when the last widget is removed or via explicit intent
 *
 * Polling strategy (active mode):
 *   - PLAYING:      Poll every 2 seconds (for progress bar updates)
 *   - PAUSED:       Poll every 4 seconds (for external state changes)
 *   - STOPPED:      Poll every 15 seconds (idle monitoring)
 *   - DISCONNECTED: Exponential backoff from 30s, capped at 60s while Wi-Fi is
 *                   attached and 300s off Wi-Fi
 *
 * Battery budget per PRD §12.2:
 *   - Active playback (4 hrs/day): < 1.5% battery via foreground service + push events
 *   - Idle (20 hrs/day): < 0.5% battery via WorkManager periodic only
 *
 * The service uses FOREGROUND_SERVICE_MEDIA_PLAYBACK type, which requires
 * the FOREGROUND_SERVICE_MEDIA_PLAYBACK permission in the manifest.
 * On Android 14+ (API 34), the service type must also be specified at runtime.
 */
class PlaybackService : Service() {

    companion object {
        private const val TAG = "PlaybackService"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "sonos_playback"

        // Idle teardown: service self-stops after this duration of STOPPED state
        // per PRD §12.1: "foreground service is torn down after 5 minutes of silence"
        private const val IDLE_TEARDOWN_MS = 5 * 60 * 1000L // 5 minutes

        // Intent actions
        const val ACTION_START = "com.sycamorecreek.sonoswidget.action.START_PLAYBACK_SERVICE"
        const val ACTION_STOP = "com.sycamorecreek.sonoswidget.action.STOP_PLAYBACK_SERVICE"
        const val ACTION_POLL_NOW = "com.sycamorecreek.sonoswidget.action.POLL_NOW"

        /** True while an instance of [PlaybackService] is alive in this process. */
        @Volatile
        var isRunning: Boolean = false
            private set

        /**
         * Starts the playback service as a foreground service.
         * Safe to call multiple times — the service handles re-entry.
         *
         * Also cancels the periodic [WidgetRefreshWorker] since the
         * foreground service handles polling at much higher frequency.
         */
        fun start(context: Context): Boolean {
            val intent = Intent(context, PlaybackService::class.java).apply {
                action = ACTION_START
            }
            return try {
                context.startForegroundService(intent)
                WidgetRefreshWorker.cancel(context)
                true
            } catch (e: RuntimeException) {
                // Android can disallow a background foreground-service start.
                // Preserve a battery-aware recovery path rather than crashing
                // from a widget broadcast or claiming that polling is active.
                Log.w(TAG, "Foreground polling service start was not allowed", e)
                WidgetRefreshWorker.schedule(context)
                false
            }
        }

        /**
         * Triggers an immediate poll cycle, resetting any backoff.
         * Call after events like OAuth login or manual IP add.
         */
        fun pollNow(context: Context): Boolean {
            val intent = Intent(context, PlaybackService::class.java).apply {
                action = ACTION_POLL_NOW
            }
            return try {
                context.startService(intent)
                true
            } catch (e: RuntimeException) {
                Log.w(TAG, "Immediate polling request was not allowed", e)
                WidgetRefreshWorker.schedule(context)
                false
            }
        }

        /**
         * Stops the playback service without starting it if it is already stopped.
         */
        fun stop(context: Context): Boolean {
            val intent = Intent(context, PlaybackService::class.java)
            return try {
                context.stopService(intent)
                true
            } catch (e: RuntimeException) {
                Log.w(TAG, "Polling service stop request failed", e)
                false
            }
        }
    }

    // Keep polling, mapping, palette extraction, and JSON serialization off Dispatchers.Main.
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var pollJob: Job? = null
    /** Coalesces loop, widget, and network-triggered refreshes into one cycle. */
    private val pollMutex = Mutex()
    /** A user/network request received mid-poll gets one immediate follow-up. */
    @Volatile private var pollRequested = false
    /** Lets a refresh cut short the loop's wait instead of riding out the backoff. */
    private val pollWake = PollWakeSignal()

    private lateinit var repository: SonosRepository
    private lateinit var genaSubscriber: SonosGenaSubscriber
    private lateinit var networkReceiver: NetworkChangeReceiver
    private lateinit var powerManager: PowerManager
    private var screenReceiverRegistered = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> {
                    Log.d(TAG, "Screen interactive — waking poll loop immediately")
                    pollWake.requestNow()
                }
                Intent.ACTION_SCREEN_OFF -> {
                    Log.d(TAG, "Screen off — pausing UPnP GENA listener")
                    serviceScope.launch { genaSubscriber.stop() }
                }
            }
        }
    }

    // Idle teardown tracking (PRD §12.1)
    @Volatile private var idleStartMs: Long = 0L

    // Exponential backoff for disconnected state
    @Volatile private var consecutiveDisconnects: Int = 0

    // Avoid redundant NotificationManager Binder IPC when track title is unchanged.
    @Volatile private var lastNotificationText: String? = null

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        Log.d(TAG, "Service created")
        repository = SonosRepository.getInstance(this)
        genaSubscriber = SonosApplication.containerFrom(this)?.genaSubscriber ?: SonosGenaSubscriber()
        powerManager = getSystemService(PowerManager::class.java)
        createNotificationChannel()

        // Wake the poll loop immediately whenever a speaker pushes a real GENA
        // state change (SEQ > 0). Coalesced with any in-flight poll by pollMutex.
        serviceScope.launch {
            genaSubscriber.events.collect { event ->
                if (event.seq > 0L) {
                    Log.d(TAG, "GENA push (${event.service.callbackKey}, seq=${event.seq}) — waking refresh")
                    pollWake.requestNow()
                }
            }
        }

        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        registerReceiver(screenReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED)
        screenReceiverRegistered = true

        // Register network callback for auto-retry on connectivity changes
        networkReceiver = NetworkChangeReceiver(this) {
            // Trigger immediate re-discovery when network becomes available
            serviceScope.launch {
                if (!repository.isConnected) {
                    Log.d(TAG, "Network restored — attempting re-discovery")
                    consecutiveDisconnects = 0 // Reset backoff on network change
                    // Also wake the loop; otherwise it sleeps out the old
                    // backoff and the reconnected speaker goes unpolled.
                    pollWake.requestNow()
                    pollOnce()
                }
            }
        }
        networkReceiver.register()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Log.d(TAG, "Stop requested")
                stopPolling()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_POLL_NOW -> {
                Log.d(TAG, "Immediate poll requested — resetting backoff")
                consecutiveDisconnects = 0
                idleStartMs = 0L
                if (pollJob?.isActive != true) {
                    // Service was restarted or not yet promoted to foreground;
                    // start foreground + poll loop so the immediate poll runs cleanly.
                    startForegroundWithNotification()
                    startPolling()
                } else {
                    // The immediate poll below refreshes once; this also restores
                    // the loop's cadence instead of leaving it on the old deadline.
                    pollWake.requestNow()
                    serviceScope.launch {
                        try {
                            pollOnce()
                        } catch (e: Exception) {
                            Log.e(TAG, "Immediate poll failed", e)
                        }
                    }
                }
                return START_STICKY
            }
            else -> {
                Log.d(TAG, "Start requested")
                // Reset idle tracking — service is being (re)started, likely by user action
                idleStartMs = 0L
                consecutiveDisconnects = 0
                startForegroundWithNotification()
                startPolling()
                return START_STICKY
            }
        }
    }

    override fun onDestroy() {
        Log.d(TAG, "Service destroyed")
        isRunning = false
        if (screenReceiverRegistered) {
            unregisterReceiver(screenReceiver)
            screenReceiverRegistered = false
        }
        networkReceiver.unregister()
        stopPolling()
        genaSubscriber.stopAsync()
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // ──────────────────────────────────────────────
    // Foreground notification
    // ──────────────────────────────────────────────

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }

        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(trackName: String? = null): Pair<Notification, String> {
        val contentText = if (!trackName.isNullOrBlank()) {
            trackName
        } else {
            getString(R.string.no_music_playing)
        }
        val launchIntent = Intent(this, SonosCompanionActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_sonos)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(contentText)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
        return notification to contentText
    }

    private fun startForegroundWithNotification() {
        val (notification, contentText) = buildNotification()
        lastNotificationText = contentText
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        )
    }

    /**
     * Updates the ongoing notification only when the displayed track text
     * actually changes, avoiding a NotificationManager Binder IPC every 2s.
     */
    private fun updateNotification(trackName: String?) {
        val desiredText = if (!trackName.isNullOrBlank()) {
            trackName
        } else {
            getString(R.string.no_music_playing)
        }
        if (desiredText == lastNotificationText) return
        lastNotificationText = desiredText
        val (notification, _) = buildNotification(trackName)
        val notificationManager = getSystemService(NotificationManager::class.java)
        notificationManager.notify(NOTIFICATION_ID, notification)
    }

    // ──────────────────────────────────────────────
    // Polling loop
    // ──────────────────────────────────────────────

    private fun startPolling() {
        if (pollJob?.isActive == true) {
            Log.d(TAG, "Polling already active")
            return
        }

        pollJob = serviceScope.launch {
            Log.d(TAG, "Polling loop started")

            // Do not blindly restore the saved IP here: the first pollOnce()
            // walks discoverAndConnect() -> trySavedSpeaker(), which validates
            // speaker identity via SavedSpeakerTargetPolicy before controlling it.
            while (isActive) {
                try {
                    pollOnce()
                } catch (e: Exception) {
                    Log.e(TAG, "Poll cycle error", e)
                }

                // Check for idle teardown (PRD §12.1)
                if (shouldTearDownForIdle()) {
                    Log.d(TAG, "Idle for ${IDLE_TEARDOWN_MS / 1000}s — tearing down service, " +
                        "scheduling WorkManager fallback")
                    WidgetRefreshWorker.schedule(this@PlaybackService)
                    stopSelf()
                    return@launch
                }

                val interval = computeNextInterval()
                if (pollWake.awaitNextPoll(interval)) {
                    Log.d(TAG, "Wait cut short by a refresh request")
                }
            }

            Log.d(TAG, "Polling loop ended")
        }
    }

    /**
     * Computes the next poll interval based on current state.
     *
     * Uses exponential backoff for disconnected state:
     * 30s → 60s → 120s → 240s → 300s (capped at 5 min).
     * Resets on successful connection or network change.
     */
    private fun computeNextInterval(): Long = PollIntervalPolicy.nextIntervalMs(
        playbackState = repository.currentPlaybackState,
        isConnected = repository.isConnected,
        isInteractive = powerManager.isInteractive,
        isOnWifi = isOnWifi(),
        isGenaActive = genaSubscriber.isReceivingEvents,
        consecutiveDisconnects = consecutiveDisconnects
    )

    private fun isOnWifi(): Boolean = NetworkUtils.isOnWifi(this)

    /**
     * Tracks idle state and determines whether to self-stop.
     *
     * Returns true if the speaker has been in STOPPED (or disconnected)
     * state for longer than [IDLE_TEARDOWN_MS].
     */
    private fun shouldTearDownForIdle(): Boolean {
        val isIdle = repository.currentPlaybackState == PlaybackState.STOPPED ||
            !repository.isConnected

        if (!isIdle) {
            // Reset idle timer when music is playing or paused
            idleStartMs = 0L
            return false
        }

        val now = System.currentTimeMillis()
        if (idleStartMs == 0L) {
            // Start tracking idle time
            idleStartMs = now
            return false
        }

        return (now - idleStartMs) >= IDLE_TEARDOWN_MS
    }

    private fun stopPolling() {
        pollJob?.cancel()
        pollJob = null
        serviceScope.launch { genaSubscriber.stop() }
        Log.d(TAG, "Polling stopped")
    }

    /**
     * Executes a single poll cycle via the repository.
     *
     * If no speaker is connected, attempts discovery first.
     * Otherwise, polls playback state and updates the widget.
     *
     * Tracks consecutive disconnect failures for exponential backoff.
     */
    private suspend fun pollOnce() {
        if (!pollMutex.tryLock()) {
            pollRequested = true
            Log.d(TAG, "Poll request coalesced; one follow-up cycle is queued")
            return
        }
        val startedAtMs = SystemClock.elapsedRealtime()
        try {
            do {
                pollRequested = false
                pollOnceLocked()
            } while (pollRequested)
        } finally {
            pollMutex.unlock()
            Log.d(TAG, "Poll cycle completed in ${SystemClock.elapsedRealtime() - startedAtMs}ms")
        }
    }

    private suspend fun pollOnceLocked() {
        // The repository owns discovery and one shared refresh gate. Keeping
        // this service to a single entry point also coalesces worker, network,
        // companion, and user-triggered refreshes.
        val state = repository.pollAndUpdate()

        if (state?.connectionMode == ConnectionMode.DISCONNECTED) {
            consecutiveDisconnects++
            updateNotification(null)
            serviceScope.launch { genaSubscriber.stop() }
            return
        }

        // Reset backoff only after an actual connected refresh.
        consecutiveDisconnects = 0

        // Update notification with current track
        val trackName = state?.currentTrack?.name?.ifBlank { null }
        updateNotification(trackName)

        // Keep UPnP GENA push subscriptions aligned with the active local coordinator
        // while the screen is interactive; tear them down on Cloud or screen-off.
        syncGenaSubscription()
    }

    private fun syncGenaSubscription() {
        val speakerIp = repository.activeSpeakerIp
        val speakerPort = repository.activeSpeakerPort
        val mode = repository.activeConnectionMode
        val isLocal = speakerIp != null &&
            (mode == ConnectionMode.LOCAL_SSDP || mode == ConnectionMode.LOCAL_MANUAL_IP)
        val localIp = if (isLocal && powerManager.isInteractive) {
            NetworkUtils.getLocalWifiIpv4Address(this)
        } else {
            null
        }
        serviceScope.launch {
            if (speakerIp != null && localIp != null) {
                genaSubscriber.syncTarget(speakerIp, speakerPort, localIp)
            } else {
                genaSubscriber.stop()
            }
        }
    }
}
