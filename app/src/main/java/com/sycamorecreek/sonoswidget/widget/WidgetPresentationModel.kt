package com.sycamorecreek.sonoswidget.widget

/**
 * Pure presentation model shared by [MiniLayout], [CompactLayout], and
 * [ExpandedLayout] so every widget size derives titles, subtitles, and
 * control-disabled states identically and is unit-testable on the JVM.
 */
internal data class WidgetPresentationModel(
    val isDisconnected: Boolean,
    val isSwitchingRoom: Boolean,
    val isApplyingGrouping: Boolean,
    val isLoadingFavorite: Boolean,
    val controlsDisabled: Boolean,
    val hasTrack: Boolean,
    val title: String,
    val subtitle: String,
    val miniSubtitle: String
) {
    companion object {
        fun from(state: SonosWidgetState, compactSearchingCopy: Boolean = false): WidgetPresentationModel {
            val isDisconnected = state.connectionMode == ConnectionMode.DISCONNECTED
            val isSwitchingRoom = state.pendingOperations.any { it.type == WidgetOperationType.SWITCHING_ROOM }
            val isApplyingGrouping = state.pendingOperations.any { it.type == WidgetOperationType.APPLYING_GROUPING }
            val isLoadingFavorite = state.pendingOperations.any { it.type == WidgetOperationType.LOADING_FAVORITE }
            val controlsDisabled = isDisconnected || state.isOffline || state.isRateLimited ||
                state.isUpdating || isSwitchingRoom || isApplyingGrouping
            val hasTrack = state.currentTrack.name.isNotBlank()

            val title = when {
                state.isOffline && !hasTrack -> "Offline"
                isDisconnected && !hasTrack -> if (compactSearchingCopy) "Searching…" else "Searching for speakers…"
                state.currentSource == "TV" -> "TV Audio"
                hasTrack -> state.currentTrack.name
                else -> "Nothing playing"
            }

            val subtitle = when {
                state.isOffline -> "No internet and no local network"
                state.isUpdating -> "Speaker is updating firmware…"
                isApplyingGrouping -> "Applying speaker grouping…"
                isSwitchingRoom -> "Switching room…"
                isLoadingFavorite -> "Preparing favorite…"
                state.isRateLimited -> "Cloud API rate limited — retrying…"
                isDisconnected && state.isReconnecting -> "Reconnecting…"
                isDisconnected -> "Check Wi-Fi connection"
                state.currentTrack.artist.isNotBlank() -> state.currentTrack.artist
                else -> "Tap play to start"
            }

            val miniSubtitle = when {
                isDisconnected && state.isReconnecting -> "Reconnecting…"
                isApplyingGrouping -> "Applying speaker grouping…"
                isSwitchingRoom -> "Switching room…"
                isLoadingFavorite -> "Preparing favorite…"
                isDisconnected -> "Check Wi-Fi connection"
                state.activeZone.displayName.isNotBlank() -> state.activeZone.displayName
                state.currentTrack.artist.isNotBlank() -> state.currentTrack.artist
                else -> "Sonos"
            }

            return WidgetPresentationModel(
                isDisconnected = isDisconnected,
                isSwitchingRoom = isSwitchingRoom,
                isApplyingGrouping = isApplyingGrouping,
                isLoadingFavorite = isLoadingFavorite,
                controlsDisabled = controlsDisabled,
                hasTrack = hasTrack,
                title = title,
                subtitle = subtitle,
                miniSubtitle = miniSubtitle
            )
        }
    }
}
