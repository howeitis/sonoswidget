package com.sycamorecreek.sonoswidget.widget

import android.graphics.Bitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.glance.GlanceComposable
import androidx.glance.GlanceModifier
import androidx.glance.action.Action
import androidx.glance.action.actionParametersOf
import androidx.glance.action.clickable
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.cornerRadius
import androidx.glance.background
import androidx.glance.currentState
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.semantics.contentDescription
import androidx.glance.semantics.semantics
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.sycamorecreek.sonoswidget.R

/**
 * Full-size (6x5+) immersive widget layout.
 *
 * Tuned to fit a standard 6x5 (~422x349dp) home-screen placement without
 * clipping while scaling gracefully to taller placements.
 */
@GlanceComposable
@androidx.compose.runtime.Composable
fun ExpandedLayout(
    state: SonosWidgetState = SonosWidgetState(),
    albumArt: Bitmap? = null,
    background: Bitmap? = null
) {
    val prefs = currentState<Preferences>()
    val showRoomSelector = prefs[SHOW_ROOM_SELECTOR_KEY] ?: false
    val showGroupingEditor = prefs[SHOW_GROUPING_EDITOR_KEY] ?: false
    val groupingDraft = prefs[GROUPING_DRAFT_KEY] ?: emptySet()
    val selectedSecondarySection = prefs[SECONDARY_SECTION_KEY]

    val presentation = WidgetPresentationModel.from(state)
    val palette = state.colorPalette
    val accent = WidgetTheme.accent(palette)

    val hasFavoritesSection = state.favorites.isNotEmpty() && state.capabilities.canPlayFavorites
    val hasQueueSection = state.capabilities.canViewQueue
    val showFavoritesAsSecondary = when {
        !hasFavoritesSection -> false
        !hasQueueSection -> true
        selectedSecondarySection == SECONDARY_SECTION_FAVORITES -> true
        selectedSecondarySection == SECONDARY_SECTION_UP_NEXT -> false
        else -> state.playbackState != PlaybackState.PLAYING
    }

    ImmersiveSurface(background = background, palette = palette) {
        Column(
            modifier = GlanceModifier
                .fillMaxSize()
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            // Group 1: banner + header
            Column(modifier = GlanceModifier.fillMaxWidth()) {
                if (state.errorMessage != null) {
                    InlineErrorBanner(state.errorMessage, actionRunCallback<RefreshStatusAction>())
                    Spacer(modifier = GlanceModifier.height(6.dp))
                }
                HeaderRow(state, presentation.controlsDisabled, showRoomSelector)
            }

            Spacer(modifier = GlanceModifier.height(8.dp))

            if (showRoomSelector) {
                // Replace the player area cleanly so switching rooms never clips off the bottom.
                RoomSelectorPanel(state)
            } else {
                // Group 2: hero (art + track info) + progress / idle shortcuts
                Column(modifier = GlanceModifier.fillMaxWidth()) {
                    NowPlayingHero(state, albumArt, presentation)

                    if (IdleActionsPolicy.isIdle(state)) {
                        Spacer(modifier = GlanceModifier.height(8.dp))
                        IdleActionsRow(state, fontSize = 11)
                    }

                    if (presentation.hasTrack &&
                        !presentation.controlsDisabled &&
                        state.capabilities.canSeek &&
                        state.currentTrack.durationMs > 0L
                    ) {
                        Spacer(modifier = GlanceModifier.height(6.dp))
                        Row(
                            modifier = GlanceModifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            SeekNudgeButton(
                                label = "-15",
                                desc = "Rewind 15 seconds",
                                callback = actionRunCallback<SeekBackAction>(
                                    actionParametersOf(TARGET_ZONE_KEY to state.activeZone.id)
                                )
                            )
                            Spacer(modifier = GlanceModifier.width(6.dp))
                            Box(modifier = GlanceModifier.defaultWeight()) {
                                StaticProgressBar(
                                    elapsedMs = state.currentTrack.elapsedMs,
                                    durationMs = state.currentTrack.durationMs,
                                    barHeight = 4.dp,
                                    showTimeLabels = true
                                )
                            }
                            Spacer(modifier = GlanceModifier.width(6.dp))
                            SeekNudgeButton(
                                label = "+15",
                                desc = "Forward 15 seconds",
                                callback = actionRunCallback<SeekForwardAction>(
                                    actionParametersOf(TARGET_ZONE_KEY to state.activeZone.id)
                                )
                            )
                        }
                    }
                }

                Spacer(modifier = GlanceModifier.height(6.dp))

                // Group 3: transport + volume
                Column(modifier = GlanceModifier.fillMaxWidth()) {
                    TransportControlsBar(state, presentation.controlsDisabled, accent)
                    Spacer(modifier = GlanceModifier.height(6.dp))
                    VolumeRow(state, presentation.controlsDisabled)
                }

                Spacer(modifier = GlanceModifier.height(8.dp))

                // Group 4: one bounded secondary section
                Column(modifier = GlanceModifier.fillMaxWidth()) {
                    if (showGroupingEditor) {
                        GroupingEditor(
                            state = state,
                            draft = groupingDraft,
                            controlsDisabled = presentation.controlsDisabled,
                            isApplying = presentation.isApplyingGrouping
                        )
                    } else {
                        SecondaryHeaderBar(
                            hasFavoritesSection = hasFavoritesSection,
                            hasQueueSection = hasQueueSection,
                            showFavoritesAsSecondary = showFavoritesAsSecondary,
                            showGroupingEntry = !presentation.controlsDisabled && state.capabilities.canGroup
                        )
                        Spacer(modifier = GlanceModifier.height(6.dp))
                        if (showFavoritesAsSecondary) {
                            FavoritesSection(state, presentation.controlsDisabled)
                        } else {
                            UpNextSection(state, hasFavoritesSection)
                        }
                    }
                }
            }

            if (state.showPermissionHint) {
                Spacer(modifier = GlanceModifier.height(6.dp))
                PermissionHintBanner()
            }
        }
    }
}

@GlanceComposable
@androidx.compose.runtime.Composable
private fun SecondaryHeaderBar(
    hasFavoritesSection: Boolean,
    hasQueueSection: Boolean,
    showFavoritesAsSecondary: Boolean,
    showGroupingEntry: Boolean
) {
    if (!hasFavoritesSection && !showGroupingEntry) return
    Row(
        modifier = GlanceModifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (hasFavoritesSection && hasQueueSection) {
            GlassChip(
                text = "Up Next",
                contentDescription = if (showFavoritesAsSecondary) "Show Up Next" else "Up Next selected",
                action = if (showFavoritesAsSecondary) actionRunCallback<SelectSecondarySectionAction>(
                    actionParametersOf(SECONDARY_SECTION_PARAMETER_KEY to SECONDARY_SECTION_UP_NEXT)
                ) else null,
                modifier = GlanceModifier.defaultWeight(),
                background = if (showFavoritesAsSecondary) WidgetTheme.Glass else WidgetTheme.GlassStrong,
                textColor = if (showFavoritesAsSecondary) WidgetTheme.TextSecondary else WidgetTheme.TextPrimary,
                bold = !showFavoritesAsSecondary,
                fontSize = 10,
                horizontalPadding = 8.dp,
                verticalPadding = 5.dp
            )
            Spacer(modifier = GlanceModifier.width(6.dp))
            GlassChip(
                text = "Favorites",
                contentDescription = if (showFavoritesAsSecondary) "Favorites selected" else "Show Favorites",
                action = if (showFavoritesAsSecondary) null else actionRunCallback<SelectSecondarySectionAction>(
                    actionParametersOf(SECONDARY_SECTION_PARAMETER_KEY to SECONDARY_SECTION_FAVORITES)
                ),
                modifier = GlanceModifier.defaultWeight(),
                background = if (showFavoritesAsSecondary) WidgetTheme.GlassStrong else WidgetTheme.Glass,
                textColor = if (showFavoritesAsSecondary) WidgetTheme.TextPrimary else WidgetTheme.TextSecondary,
                bold = showFavoritesAsSecondary,
                fontSize = 10,
                horizontalPadding = 8.dp,
                verticalPadding = 5.dp
            )
        }
        if (showGroupingEntry) {
            if (hasFavoritesSection && hasQueueSection) Spacer(modifier = GlanceModifier.width(6.dp))
            GlassChip(
                text = "Play in…",
                contentDescription = "Edit speaker grouping",
                action = actionRunCallback<OpenGroupingEditorAction>(),
                textColor = WidgetTheme.TextSecondary,
                fontSize = 10,
                horizontalPadding = 9.dp,
                verticalPadding = 5.dp
            )
        }
    }
}

@GlanceComposable
@androidx.compose.runtime.Composable
private fun UpNextSection(
    state: SonosWidgetState,
    hasFavoritesSection: Boolean
) {
    Column(modifier = GlanceModifier.fillMaxWidth()) {
        SectionHeader(
            title = if (state.queue.isEmpty()) "Up Next" else "Up Next · ${state.queue.size}"
        )
        Spacer(modifier = GlanceModifier.height(4.dp))
        if (state.queue.isEmpty()) {
            Text(
                text = "Queue is empty",
                style = TextStyle(
                    color = ColorProvider(WidgetTheme.TextTertiary),
                    fontSize = 12.sp
                )
            )
            if (!hasFavoritesSection) {
                Spacer(modifier = GlanceModifier.height(6.dp))
                GlassChip(
                    text = "Open Sonos",
                    contentDescription = "Open the Sonos app",
                    action = actionRunCallback<OpenSonosAppAction>(),
                    textColor = WidgetTheme.TextSecondary,
                    fontSize = 10,
                    horizontalPadding = 10.dp,
                    verticalPadding = 5.dp
                )
            }
        } else {
            val visibleItems = state.queue.take(3)
            visibleItems.forEach { item -> QueueItemRow(item, state.activeZone.id) }
            val hiddenCount = state.queue.size - visibleItems.size
            if (hiddenCount > 0) {
                Text(
                    text = "+$hiddenCount more in Sonos",
                    style = TextStyle(
                        color = ColorProvider(WidgetTheme.TextTertiary),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium
                    ),
                    modifier = GlanceModifier
                        .padding(top = 2.dp)
                        .clickable(actionRunCallback<OpenSonosAppAction>())
                )
            }
        }
    }
}

@GlanceComposable
@androidx.compose.runtime.Composable
private fun GroupingEditor(
    state: SonosWidgetState,
    draft: Set<String>,
    controlsDisabled: Boolean,
    isApplying: Boolean
) {
    // Keep the active coordinator and currently grouped speakers first so the
    // active room is never cut off in large households (>6 speakers).
    val orderedZones = state.zones.sortedWith(
        compareByDescending<Zone> { it.id == state.activeZone.id }
            .thenByDescending { it.groupId == state.activeZone.groupId }
    )
    val visibleZones = orderedZones.take(6)

    Column(modifier = GlanceModifier.fillMaxWidth()) {
        Row(modifier = GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "PLAY IN…",
                style = TextStyle(
                    color = ColorProvider(WidgetTheme.TextSecondary),
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold
                )
            )
            Spacer(modifier = GlanceModifier.defaultWeight())
            GlassChip(
                text = "Cancel",
                contentDescription = "Cancel speaker grouping changes",
                action = actionRunCallback<CancelGroupingEditorAction>(),
                textColor = WidgetTheme.TextTertiary,
                fontSize = 10,
                horizontalPadding = 8.dp,
                verticalPadding = 5.dp
            )
        }
        Spacer(modifier = GlanceModifier.height(6.dp))
        visibleZones.chunked(3).forEachIndexed { rowIndex, row ->
            if (rowIndex > 0) Spacer(modifier = GlanceModifier.height(6.dp))
            Row(modifier = GlanceModifier.fillMaxWidth()) {
                row.forEachIndexed { index, zone ->
                    if (index > 0) Spacer(modifier = GlanceModifier.width(6.dp))
                    val isOffline = zone.id in state.offlineSpeakerIds
                    val selected = !isOffline && (zone.id in draft || zone.id == state.activeZone.id)
                    val label = when {
                        isOffline -> "${zone.displayName}, offline"
                        selected -> "${zone.displayName}, selected"
                        else -> "${zone.displayName}, not selected"
                    }
                    GlassChip(
                        text = zone.displayName.take(12),
                        contentDescription = label,
                        action = if (isOffline || zone.id == state.activeZone.id) null else actionRunCallback<ToggleGroupingDraftAction>(
                            actionParametersOf(SPEAKER_UUID_KEY to zone.id)
                        ),
                        modifier = GlanceModifier.defaultWeight(),
                        background = if (selected) WidgetTheme.accentGlass(state.colorPalette) else WidgetTheme.Glass,
                        textColor = when {
                            isOffline -> WidgetTheme.Disabled
                            selected -> WidgetTheme.TextPrimary
                            else -> WidgetTheme.TextSecondary
                        },
                        bold = selected,
                        fontSize = 10,
                        horizontalPadding = 6.dp,
                        verticalPadding = 6.dp
                    )
                }
                repeat(3 - row.size) {
                    if (row.isNotEmpty()) Spacer(modifier = GlanceModifier.width(6.dp))
                    Box(modifier = GlanceModifier.defaultWeight()) {}
                }
            }
        }
        Spacer(modifier = GlanceModifier.height(6.dp))
        Row(
            modifier = GlanceModifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            GlassChip(
                text = when {
                    isApplying -> "Applying…"
                    controlsDisabled -> "Connect to speakers’ Wi-Fi to apply"
                    else -> "Apply"
                },
                contentDescription = "Apply speaker grouping changes",
                action = if (controlsDisabled) null else actionRunCallback<ApplyGroupingDraftAction>(),
                textColor = if (controlsDisabled) WidgetTheme.Disabled else WidgetTheme.TextPrimary,
                background = if (controlsDisabled) WidgetTheme.Glass else WidgetTheme.accentGlass(state.colorPalette),
                bold = !controlsDisabled,
                fontSize = 11,
                horizontalPadding = 14.dp,
                verticalPadding = 6.dp
            )
            if (orderedZones.size > visibleZones.size) {
                Spacer(modifier = GlanceModifier.width(8.dp))
                Text(
                    text = "+${orderedZones.size - visibleZones.size} more",
                    style = TextStyle(
                        color = ColorProvider(WidgetTheme.TextTertiary),
                        fontSize = 10.sp
                    )
                )
            }
        }
    }
}

// ──────────────────────────────────────────────
// Header: room pill + connection indicator
// ──────────────────────────────────────────────

@GlanceComposable
@androidx.compose.runtime.Composable
private fun HeaderRow(
    state: SonosWidgetState,
    controlsDisabled: Boolean,
    showRoomSelector: Boolean
) {
    Row(
        modifier = GlanceModifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (showRoomSelector) {
            GlassChip(
                text = "Back",
                contentDescription = "Close room selector",
                action = actionRunCallback<ToggleRoomSelectorAction>(),
                textColor = WidgetTheme.TextSecondary,
                fontSize = 10,
                horizontalPadding = 10.dp,
                verticalPadding = 5.dp
            )
            Spacer(modifier = GlanceModifier.width(8.dp))
            Text(
                text = "SWITCH ROOM",
                style = TextStyle(
                    color = ColorProvider(WidgetTheme.TextTertiary),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
            )
        } else if (state.connectionMode == ConnectionMode.DISCONNECTED) {
            GlassChip(
                text = "Reconnect",
                contentDescription = "Reconnect to Sonos speakers",
                action = actionRunCallback<RefreshStatusAction>(),
                textColor = WidgetTheme.TextSecondary,
                fontSize = 10,
                horizontalPadding = 10.dp,
                verticalPadding = 5.dp
            )
        } else if (!controlsDisabled && state.activeZone.displayName.isNotBlank()) {
            GlassChip(
                text = state.activeZone.displayName.uppercase(),
                contentDescription = "Room: ${state.activeZone.displayName}. Tap to switch rooms",
                action = actionRunCallback<ToggleRoomSelectorAction>(),
                leadingIcon = R.drawable.ic_speaker_device,
                textColor = WidgetTheme.TextSecondary,
                fontSize = 10,
                horizontalPadding = 10.dp,
                verticalPadding = 5.dp
            )
        } else {
            Text(
                text = if (state.isOffline) "OFFLINE" else "SONOS",
                style = TextStyle(
                    color = ColorProvider(WidgetTheme.TextTertiary),
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold
                )
            )
        }

        Spacer(modifier = GlanceModifier.defaultWeight())

        val modeIcon = connectionModeIconRes(state.connectionMode)
        if (!controlsDisabled && !showRoomSelector && modeIcon != null) {
            ThemedIcon(
                resId = modeIcon,
                size = 14.dp,
                tint = WidgetTheme.TextTertiary,
                contentDescription = if (state.connectionMode == ConnectionMode.CLOUD)
                    "Connected via cloud" else "Connected via manual IP"
            )
        }
    }
}

// ──────────────────────────────────────────────
// Now Playing hero
// ──────────────────────────────────────────────

@GlanceComposable
@androidx.compose.runtime.Composable
private fun NowPlayingHero(
    state: SonosWidgetState,
    albumArt: Bitmap?,
    presentation: WidgetPresentationModel
) {
    Row(
        modifier = GlanceModifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        AlbumArtWithBadge(
            albumArt = albumArt,
            state = state,
            size = 92.dp,
            hasTrack = presentation.hasTrack
        )

        Spacer(modifier = GlanceModifier.width(14.dp))

        Column(modifier = GlanceModifier.defaultWeight()) {
            Text(
                text = presentation.title,
                style = TextStyle(
                    color = ColorProvider(WidgetTheme.TextPrimary),
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold
                ),
                maxLines = 2
            )

            Spacer(modifier = GlanceModifier.height(3.dp))

            Text(
                text = presentation.subtitle,
                style = TextStyle(
                    color = ColorProvider(WidgetTheme.TextSecondary),
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium
                ),
                maxLines = 1
            )

            if (presentation.hasTrack && state.currentTrack.album.isNotBlank() && !presentation.controlsDisabled) {
                Spacer(modifier = GlanceModifier.height(2.dp))
                Text(
                    text = state.currentTrack.album,
                    style = TextStyle(
                        color = ColorProvider(WidgetTheme.TextTertiary),
                        fontSize = 11.sp
                    ),
                    maxLines = 1
                )
            }
        }
    }
}

// ──────────────────────────────────────────────
// Transport controls
// ──────────────────────────────────────────────

@GlanceComposable
@androidx.compose.runtime.Composable
private fun TransportControlsBar(
    state: SonosWidgetState,
    controlsDisabled: Boolean,
    accent: Color
) {
    // TalkBack automatically announces activation instructions ("Double tap to activate").
    val shuffleLabel = if (state.shuffleEnabled) "Shuffle on" else "Shuffle off"
    val repeatLabel = when (state.repeatMode) {
        RepeatMode.NONE -> "Repeat off"
        RepeatMode.ALL -> "Repeat all"
        RepeatMode.ONE -> "Repeat one"
    }

    Row(
        modifier = GlanceModifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        GlassIconButton(
            resId = R.drawable.ic_shuffle,
            contentDescription = shuffleLabel,
            action = actionRunCallback<ToggleShuffleAction>(
                actionParametersOf(TARGET_ZONE_KEY to state.activeZone.id)
            ),
            enabled = !controlsDisabled && state.capabilities.canShuffle,
            boxSize = 40.dp,
            iconSize = 20.dp,
            tint = if (state.shuffleEnabled) accent else WidgetTheme.TextTertiary
        )

        Spacer(modifier = GlanceModifier.defaultWeight())

        GlassIconButton(
            resId = R.drawable.ic_skip_previous,
            contentDescription = "Previous track",
            action = actionRunCallback<PreviousTrackAction>(
                actionParametersOf(TARGET_ZONE_KEY to state.activeZone.id)
            ),
            enabled = !controlsDisabled && state.capabilities.canPrevious,
            boxSize = 44.dp,
            iconSize = 26.dp
        )

        Spacer(modifier = GlanceModifier.width(16.dp))

        PlayPauseButton(
            isPlaying = state.playbackState == PlaybackState.PLAYING,
            enabled = !controlsDisabled && state.capabilities.canPlayPause,
            action = actionRunCallback<PlayPauseAction>(
                actionParametersOf(TARGET_ZONE_KEY to state.activeZone.id)
            ),
            size = 50.dp,
            iconSize = 26.dp
        )

        Spacer(modifier = GlanceModifier.width(16.dp))

        GlassIconButton(
            resId = R.drawable.ic_skip_next,
            contentDescription = "Next track",
            action = actionRunCallback<NextTrackAction>(
                actionParametersOf(TARGET_ZONE_KEY to state.activeZone.id)
            ),
            enabled = !controlsDisabled && state.capabilities.canNext,
            boxSize = 44.dp,
            iconSize = 26.dp
        )

        Spacer(modifier = GlanceModifier.defaultWeight())

        GlassIconButton(
            resId = if (state.repeatMode == RepeatMode.ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat,
            contentDescription = repeatLabel,
            action = actionRunCallback<CycleRepeatAction>(
                actionParametersOf(TARGET_ZONE_KEY to state.activeZone.id)
            ),
            enabled = !controlsDisabled && state.capabilities.canRepeat,
            boxSize = 40.dp,
            iconSize = 20.dp,
            tint = if (state.repeatMode != RepeatMode.NONE) accent else WidgetTheme.TextTertiary
        )
    }
}

// ──────────────────────────────────────────────
// Volume pill (distinct − / + icons + dedicated mute icon)
// ──────────────────────────────────────────────

@GlanceComposable
@androidx.compose.runtime.Composable
private fun VolumeRow(
    state: SonosWidgetState,
    controlsDisabled: Boolean
) {
    Row(
        modifier = GlanceModifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Slim glass pill: − 45% +
        Row(
            modifier = GlanceModifier
                .cornerRadius(18.dp)
                .background(WidgetTheme.Glass)
                .padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            GlassIconButton(
                resId = R.drawable.ic_remove,
                contentDescription = "Decrease volume",
                action = actionRunCallback<VolumeDownAction>(
                    actionParametersOf(TARGET_ZONE_KEY to state.activeZone.id)
                ),
                enabled = !controlsDisabled && state.capabilities.canChangeVolume,
                boxSize = 38.dp,
                iconSize = 18.dp,
                tint = WidgetTheme.TextSecondary
            )
            Text(
                text = "${state.volume}%",
                style = TextStyle(
                    color = ColorProvider(
                        if (controlsDisabled) WidgetTheme.Disabled else WidgetTheme.TextPrimary
                    ),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold
                ),
                modifier = GlanceModifier
                    .padding(horizontal = 4.dp)
                    .semantics { contentDescription = "Volume: ${state.volume} percent" }
            )
            GlassIconButton(
                resId = R.drawable.ic_add,
                contentDescription = "Increase volume",
                action = actionRunCallback<VolumeUpAction>(
                    actionParametersOf(TARGET_ZONE_KEY to state.activeZone.id)
                ),
                enabled = !controlsDisabled && state.capabilities.canChangeVolume,
                boxSize = 38.dp,
                iconSize = 18.dp,
                tint = WidgetTheme.TextSecondary
            )
        }

        Spacer(modifier = GlanceModifier.width(8.dp))

        GlassIconButton(
            resId = if (state.volumeMuted) R.drawable.ic_volume_off else R.drawable.ic_volume_up,
            contentDescription = if (state.volumeMuted) "Unmute" else "Mute",
            action = actionRunCallback<ToggleMuteAction>(
                actionParametersOf(TARGET_ZONE_KEY to state.activeZone.id)
            ),
            enabled = !controlsDisabled && state.capabilities.canMute,
            boxSize = 38.dp,
            iconSize = 18.dp,
            tint = if (state.volumeMuted) WidgetTheme.TextPrimary else WidgetTheme.TextTertiary,
            glass = true
        )

        Spacer(modifier = GlanceModifier.defaultWeight())
    }
}

@GlanceComposable
@androidx.compose.runtime.Composable
private fun SeekNudgeButton(
    label: String,
    desc: String,
    callback: Action
) {
    Box(
        modifier = GlanceModifier
            .size(36.dp)
            .semantics { contentDescription = desc }
            .clickable(callback),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            style = TextStyle(
                color = ColorProvider(WidgetTheme.TextTertiary),
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
        )
    }
}

// ──────────────────────────────────────────────
// Favorites strip
// ──────────────────────────────────────────────

@GlanceComposable
@androidx.compose.runtime.Composable
private fun FavoritesSection(
    state: SonosWidgetState,
    controlsDisabled: Boolean
) {
    if (state.favorites.isEmpty()) return

    Column(modifier = GlanceModifier.fillMaxWidth()) {
        val prefs = currentState<Preferences>()
        val showFavorites = prefs[booleanPreferencesKey("show_favorites")] ?: true

        SectionHeader(
            title = "Favorites",
            expanded = showFavorites,
            action = actionRunCallback<ToggleFavoritesAction>()
        )

        if (showFavorites) {
            Spacer(modifier = GlanceModifier.height(6.dp))

            val rowSize = 3
            val visibleFavorites = state.favorites.take(6)
            val chunks = visibleFavorites.chunked(rowSize)

            chunks.forEachIndexed { rowIndex, chunk ->
                if (rowIndex > 0) Spacer(modifier = GlanceModifier.height(6.dp))
                Row(modifier = GlanceModifier.fillMaxWidth()) {
                    chunk.forEachIndexed { index, fav ->
                        if (index > 0) Spacer(modifier = GlanceModifier.width(6.dp))
                        Box(
                            modifier = GlanceModifier
                                .defaultWeight()
                                .cornerRadius(12.dp)
                                .background(WidgetTheme.Glass)
                                .padding(horizontal = 8.dp, vertical = 7.dp)
                                .semantics { contentDescription = "Play ${fav.title}" }
                                .let { mod ->
                                    if (controlsDisabled) mod
                                    else mod.clickable(
                                        actionRunCallback<PlayFavoriteAction>(
                                            actionParametersOf(
                                                FAVORITE_ID_KEY to fav.id,
                                                FAVORITE_TITLE_KEY to fav.title,
                                                TARGET_ZONE_KEY to state.activeZone.id
                                            )
                                        )
                                    )
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = fav.title,
                                style = TextStyle(
                                    color = ColorProvider(
                                        if (controlsDisabled) WidgetTheme.Disabled
                                        else WidgetTheme.TextSecondary
                                    ),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium
                                ),
                                maxLines = 1
                            )
                        }
                    }

                    if (chunk.size < rowSize) {
                        repeat(rowSize - chunk.size) {
                            Spacer(modifier = GlanceModifier.width(6.dp))
                            Box(modifier = GlanceModifier.defaultWeight()) {}
                        }
                    }
                }
            }
        }
    }
}

// ──────────────────────────────────────────────
// Queue row
// ──────────────────────────────────────────────

@GlanceComposable
@androidx.compose.runtime.Composable
private fun QueueItemRow(item: QueueItem, targetZoneId: String) {
    val queueItemLabel = if (item.artist.isNotBlank()) {
        "Play ${item.trackName} by ${item.artist}"
    } else {
        "Play ${item.trackName}"
    }
    Row(
        modifier = GlanceModifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .semantics { contentDescription = queueItemLabel }
            .clickable(
                actionRunCallback<JumpToQueueItemAction>(
                    actionParametersOf(QUEUE_TRACK_NR_KEY to item.position, TARGET_ZONE_KEY to targetZoneId)
                )
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = item.trackName,
            style = TextStyle(
                color = ColorProvider(WidgetTheme.TextSecondary),
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium
            ),
            maxLines = 1,
            modifier = GlanceModifier.defaultWeight()
        )

        if (item.artist.isNotBlank()) {
            Spacer(modifier = GlanceModifier.width(8.dp))
            Text(
                text = item.artist,
                style = TextStyle(
                    color = ColorProvider(WidgetTheme.TextTertiary),
                    fontSize = 11.sp
                ),
                maxLines = 1
            )
        }
    }
}

// ──────────────────────────────────────────────
// Room selector
// ──────────────────────────────────────────────

@GlanceComposable
@androidx.compose.runtime.Composable
private fun RoomSelectorPanel(state: SonosWidgetState) {
    val otherZones = state.zones.filter { it.id != state.activeZone.id }

    if (otherZones.isEmpty()) {
        Box(
            modifier = GlanceModifier
                .fillMaxWidth()
                .cornerRadius(14.dp)
                .background(WidgetTheme.Glass)
                .padding(14.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "No other rooms found",
                style = TextStyle(
                    color = ColorProvider(WidgetTheme.TextTertiary),
                    fontSize = 12.sp
                )
            )
        }
        return
    }

    Column(
        modifier = GlanceModifier
            .fillMaxWidth()
            .cornerRadius(14.dp)
            .background(WidgetTheme.Glass)
            .padding(10.dp)
    ) {
        val rowSize = 2
        val visibleZones = otherZones.take(8)
        visibleZones.chunked(rowSize).forEachIndexed { rowIndex, chunk ->
            if (rowIndex > 0) Spacer(modifier = GlanceModifier.height(6.dp))
            Row(
                modifier = GlanceModifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                chunk.forEachIndexed { index, zone ->
                    if (index > 0) Spacer(modifier = GlanceModifier.width(6.dp))
                    Box(
                        modifier = GlanceModifier
                            .defaultWeight()
                            .cornerRadius(12.dp)
                            .background(WidgetTheme.GlassStrong)
                            .padding(horizontal = 10.dp, vertical = 10.dp)
                            .semantics { contentDescription = "Switch to ${zone.displayName}" }
                            .clickable(
                                actionRunCallback<SwitchZoneAction>(
                                    actionParametersOf(ZONE_ID_KEY to zone.id)
                                )
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = zone.displayName.take(18),
                            style = TextStyle(
                                color = ColorProvider(WidgetTheme.TextPrimary),
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium
                            ),
                            maxLines = 1
                        )
                    }
                }
                if (chunk.size < rowSize) {
                    repeat(rowSize - chunk.size) {
                        Spacer(modifier = GlanceModifier.width(6.dp))
                        Box(modifier = GlanceModifier.defaultWeight()) {}
                    }
                }
            }
        }
        if (otherZones.size > visibleZones.size) {
            Spacer(modifier = GlanceModifier.height(8.dp))
            GlassChip(
                text = "More rooms…",
                contentDescription = "Open all rooms in the Sonos Widget companion",
                action = actionRunCallback<OpenRoomChooserAction>(),
                textColor = WidgetTheme.TextSecondary,
                fontSize = 10,
                horizontalPadding = 10.dp,
                verticalPadding = 6.dp
            )
        }
    }
}
