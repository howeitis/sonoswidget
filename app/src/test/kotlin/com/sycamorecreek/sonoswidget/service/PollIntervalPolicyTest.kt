package com.sycamorecreek.sonoswidget.service

import com.sycamorecreek.sonoswidget.widget.PlaybackState
import org.junit.Assert.assertEquals
import org.junit.Test

class PollIntervalPolicyTest {

    @Test
    fun `standard polling cadence applies when GENA push is not confirmed`() {
        assertEquals(
            PollIntervalPolicy.POLL_PLAYING_MS,
            PollIntervalPolicy.nextIntervalMs(
                playbackState = PlaybackState.PLAYING,
                isConnected = true,
                isInteractive = true,
                isOnWifi = true,
                isGenaActive = false,
                consecutiveDisconnects = 0
            )
        )
        assertEquals(
            PollIntervalPolicy.POLL_PAUSED_MS,
            PollIntervalPolicy.nextIntervalMs(
                playbackState = PlaybackState.PAUSED,
                isConnected = true,
                isInteractive = true,
                isOnWifi = true,
                isGenaActive = false,
                consecutiveDisconnects = 0
            )
        )
        assertEquals(
            PollIntervalPolicy.POLL_STOPPED_MS,
            PollIntervalPolicy.nextIntervalMs(
                playbackState = PlaybackState.STOPPED,
                isConnected = true,
                isInteractive = true,
                isOnWifi = true,
                isGenaActive = false,
                consecutiveDisconnects = 0
            )
        )
    }

    @Test
    fun `confirmed GENA push relaxes polling cadence while keeping transitions brisk`() {
        assertEquals(
            PollIntervalPolicy.GENA_PLAYING_MS,
            PollIntervalPolicy.nextIntervalMs(
                playbackState = PlaybackState.PLAYING,
                isConnected = true,
                isInteractive = true,
                isOnWifi = true,
                isGenaActive = true,
                consecutiveDisconnects = 0
            )
        )
        assertEquals(
            PollIntervalPolicy.POLL_PLAYING_MS,
            PollIntervalPolicy.nextIntervalMs(
                playbackState = PlaybackState.TRANSITIONING,
                isConnected = true,
                isInteractive = true,
                isOnWifi = true,
                isGenaActive = true,
                consecutiveDisconnects = 0
            )
        )
        assertEquals(
            PollIntervalPolicy.GENA_PAUSED_MS,
            PollIntervalPolicy.nextIntervalMs(
                playbackState = PlaybackState.PAUSED,
                isConnected = true,
                isInteractive = true,
                isOnWifi = true,
                isGenaActive = true,
                consecutiveDisconnects = 0
            )
        )
        assertEquals(
            PollIntervalPolicy.GENA_STOPPED_MS,
            PollIntervalPolicy.nextIntervalMs(
                playbackState = PlaybackState.STOPPED,
                isConnected = true,
                isInteractive = true,
                isOnWifi = true,
                isGenaActive = true,
                consecutiveDisconnects = 0
            )
        )
    }

    @Test
    fun `screen off enforces 60s floor and disconnected backoff respects Wi-Fi cap`() {
        assertEquals(
            PollIntervalPolicy.POLL_SCREEN_OFF_MS,
            PollIntervalPolicy.nextIntervalMs(
                playbackState = PlaybackState.PLAYING,
                isConnected = true,
                isInteractive = false,
                isOnWifi = true,
                isGenaActive = false,
                consecutiveDisconnects = 0
            )
        )
        assertEquals(
            PollIntervalPolicy.POLL_DISCONNECTED_WIFI_MAX_MS,
            PollIntervalPolicy.nextIntervalMs(
                playbackState = PlaybackState.STOPPED,
                isConnected = false,
                isInteractive = true,
                isOnWifi = true,
                isGenaActive = false,
                consecutiveDisconnects = 4
            )
        )
        assertEquals(
            PollIntervalPolicy.POLL_DISCONNECTED_MAX_MS,
            PollIntervalPolicy.nextIntervalMs(
                playbackState = PlaybackState.STOPPED,
                isConnected = false,
                isInteractive = false,
                isOnWifi = false,
                isGenaActive = false,
                consecutiveDisconnects = 4
            )
        )
    }
}
