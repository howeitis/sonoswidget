package com.sycamorecreek.sonoswidget.service

import com.sycamorecreek.sonoswidget.widget.PlaybackState

/**
 * Pure, JVM-testable polling interval policy for [PlaybackService].
 *
 * When UPnP GENA event subscriptions are active and confirmed (`isGenaActive`),
 * state changes (play/pause, track skip, volume, mute, grouping) arrive in
 * ~100ms via speaker push notifications, allowing the fallback poll cadence to
 * relax dramatically while preserving smooth progress updates and `FOLLOW_PLAYING`
 * responsiveness. If GENA is unavailable (Cloud mode or restrictive Wi-Fi), the
 * standard brisk polling cadence applies automatically.
 */
internal object PollIntervalPolicy {
    // Standard polling intervals (no GENA push)
    const val POLL_PLAYING_MS = 2_000L
    const val POLL_PAUSED_MS = 4_000L
    const val POLL_STOPPED_MS = 15_000L

    // Relaxed fallback intervals while UPnP GENA push events are confirmed
    const val GENA_PLAYING_MS = 6_000L
    const val GENA_PAUSED_MS = 30_000L
    const val GENA_STOPPED_MS = 30_000L

    // Screen-off cap
    const val POLL_SCREEN_OFF_MS = 60_000L

    // Disconnected exponential backoff
    const val POLL_DISCONNECTED_BASE_MS = 30_000L
    const val POLL_DISCONNECTED_MAX_MS = 300_000L
    const val POLL_DISCONNECTED_WIFI_MAX_MS = 60_000L

    fun nextIntervalMs(
        playbackState: PlaybackState,
        isConnected: Boolean,
        isInteractive: Boolean,
        isOnWifi: Boolean,
        isGenaActive: Boolean,
        consecutiveDisconnects: Int
    ): Long {
        val activeInterval = when {
            playbackState == PlaybackState.TRANSITIONING -> POLL_PLAYING_MS
            playbackState == PlaybackState.PLAYING ->
                if (isGenaActive) GENA_PLAYING_MS else POLL_PLAYING_MS
            playbackState == PlaybackState.PAUSED ->
                if (isGenaActive) GENA_PAUSED_MS else POLL_PAUSED_MS
            !isConnected -> {
                val cap = if (isOnWifi) POLL_DISCONNECTED_WIFI_MAX_MS else POLL_DISCONNECTED_MAX_MS
                val backoff = POLL_DISCONNECTED_BASE_MS * (1L shl consecutiveDisconnects.coerceIn(0, 4))
                backoff.coerceAtMost(cap)
            }
            else -> if (isGenaActive) GENA_STOPPED_MS else POLL_STOPPED_MS
        }
        return if (!isInteractive) maxOf(activeInterval, POLL_SCREEN_OFF_MS) else activeInterval
    }
}
