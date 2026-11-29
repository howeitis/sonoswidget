package com.sycamorecreek.sonoswidget.widget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetPresentationModelTest {

    @Test
    fun `playing track exposes track title, artist subtitle, room miniSubtitle, and enabled controls`() {
        val state = SonosWidgetState(
            connectionMode = ConnectionMode.LOCAL_SSDP,
            playbackState = PlaybackState.PLAYING,
            activeZone = Zone(id = "z1", displayName = "Living Room"),
            currentTrack = Track(name = "Bohemian Rhapsody", artist = "Queen")
        )

        val model = WidgetPresentationModel.from(state)
        assertEquals("Bohemian Rhapsody", model.title)
        assertEquals("Queen", model.subtitle)
        assertEquals("Living Room", model.miniSubtitle)
        assertFalse(model.controlsDisabled)
        assertTrue(model.hasTrack)
    }

    @Test
    fun `TV source shows TV Audio title`() {
        val state = SonosWidgetState(
            connectionMode = ConnectionMode.LOCAL_SSDP,
            currentSource = "TV"
        )
        assertEquals("TV Audio", WidgetPresentationModel.from(state).title)
    }

    @Test
    fun `disconnected without track switches between compact and full searching copy`() {
        val state = SonosWidgetState(
            connectionMode = ConnectionMode.DISCONNECTED,
            isReconnecting = true
        )

        val full = WidgetPresentationModel.from(state, compactSearchingCopy = false)
        assertEquals("Searching for speakers…", full.title)
        assertEquals("Reconnecting…", full.subtitle)
        assertEquals("Reconnecting…", full.miniSubtitle)
        assertTrue(full.controlsDisabled)

        val compact = WidgetPresentationModel.from(state, compactSearchingCopy = true)
        assertEquals("Searching…", compact.title)
    }

    @Test
    fun `offline and pending operations surface clear status copy and lock controls where needed`() {
        val switching = WidgetPresentationModel.from(
            SonosWidgetState(
                connectionMode = ConnectionMode.LOCAL_SSDP,
                currentTrack = Track(name = "Song", artist = "Artist"),
                pendingOperations = listOf(
                    PendingWidgetOperation(id = "sw-1", type = WidgetOperationType.SWITCHING_ROOM)
                )
            )
        )
        assertTrue(switching.isSwitchingRoom)
        assertTrue(switching.controlsDisabled)
        assertEquals("Switching room…", switching.subtitle)
        assertEquals("Switching room…", switching.miniSubtitle)

        val loadingFav = WidgetPresentationModel.from(
            SonosWidgetState(
                connectionMode = ConnectionMode.LOCAL_SSDP,
                pendingOperations = listOf(
                    PendingWidgetOperation(id = "fav-1", type = WidgetOperationType.LOADING_FAVORITE)
                )
            )
        )
        assertTrue(loadingFav.isLoadingFavorite)
        assertFalse(loadingFav.controlsDisabled)
        assertEquals("Preparing favorite…", loadingFav.subtitle)

        val offline = WidgetPresentationModel.from(
            SonosWidgetState(connectionMode = ConnectionMode.DISCONNECTED, isOffline = true)
        )
        assertEquals("Offline", offline.title)
        assertEquals("No internet and no local network", offline.subtitle)
        assertTrue(offline.controlsDisabled)
    }
}
