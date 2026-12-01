package com.sycamorecreek.sonoswidget.widget

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.glance.GlanceId
import androidx.glance.action.ActionParameters
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.state.getAppWidgetState
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.state.PreferencesGlanceStateDefinition
import com.sycamorecreek.sonoswidget.app.SonosAppLauncher
import com.sycamorecreek.sonoswidget.app.SonosCompanionActivity
import com.sycamorecreek.sonoswidget.data.SonosRepository
import com.sycamorecreek.sonoswidget.service.PlaybackService

/**
 * Glance ActionCallback handlers for widget controls.
 *
 * Every speaker command validates against current [WidgetCapabilities] and
 * [TARGET_ZONE_KEY] before triggering haptic confirmation or sending a command.
 */

private const val TAG = "WidgetActions"

/**
 * Ensures the foreground polling service is active after idle teardown without
 * spamming startForegroundService/WorkManager cancellation on rapid taps.
 */
private fun ensureServiceRunning(context: Context) {
    if (!PlaybackService.isRunning) {
        PlaybackService.start(context)
    }
}

/**
 * The room a tapped render was showing, baked into the RemoteViews action so a
 * delayed launcher delivery aimed at room A never executes on room B.
 */
val TARGET_ZONE_KEY = ActionParameters.Key<String>("target_zone_id")
val ZONE_ID_KEY = ActionParameters.Key<String>("zone_id")
val SPEAKER_UUID_KEY = ActionParameters.Key<String>("speaker_uuid")
val QUEUE_TRACK_NR_KEY = ActionParameters.Key<Int>("queue_track_nr")
val FAVORITE_ID_KEY = ActionParameters.Key<String>("favorite_id")
val FAVORITE_TITLE_KEY = ActionParameters.Key<String>("favorite_title")

// Per-widget Glance preference keys
val SHOW_ROOM_SELECTOR_KEY = booleanPreferencesKey("show_room_selector")
val SHOW_GROUPING_EDITOR_KEY = booleanPreferencesKey("show_grouping_editor")
val GROUPING_DRAFT_KEY = stringSetPreferencesKey("grouping_draft_ids")
val GROUPING_DRAFT_TARGET_KEY = stringPreferencesKey("grouping_draft_target")
internal val SECONDARY_SECTION_KEY = stringPreferencesKey("secondary_section")
internal val SECONDARY_SECTION_PARAMETER_KEY = ActionParameters.Key<String>("secondary_section")
internal const val SECONDARY_SECTION_UP_NEXT = "up_next"
internal const val SECONDARY_SECTION_FAVORITES = "favorites"

private const val SEEK_STEP_MS = 15_000L

/**
 * Pure guard deciding whether an action dispatched from an older render may
 * still be executed. Exercised directly by JVM unit tests.
 */
internal fun canDispatchAction(
    state: SonosWidgetState,
    renderedTargetId: String?,
    supported: Boolean
): Boolean {
    if (!supported) return false
    if (state.connectionMode == ConnectionMode.DISCONNECTED ||
        state.isOffline || state.isRateLimited || state.isUpdating
    ) {
        return false
    }
    if (state.pendingOperations.any {
            it.type == WidgetOperationType.SWITCHING_ROOM ||
                it.type == WidgetOperationType.APPLYING_GROUPING
        }
    ) {
        return false
    }
    return renderedTargetId.isNullOrBlank() || renderedTargetId == state.activeZone.id
}

private fun canDispatch(
    repo: SonosRepository,
    supported: Boolean,
    action: String,
    parameters: ActionParameters
): Boolean {
    val state = repo.widgetState.value
    val renderedTargetId = parameters[TARGET_ZONE_KEY]
    if (!canDispatchAction(state, renderedTargetId, supported)) {
        Log.d(
            TAG,
            "$action ignored: unavailable, unsupported, or aimed at " +
                "${renderedTargetId ?: "no room"} while ${state.activeZone.id} is active"
        )
        return false
    }
    return true
}

// ──────────────────────────────────────────────
// Transport controls
// ──────────────────────────────────────────────

class PlayPauseAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        Log.d(TAG, "PlayPauseAction triggered")
        ensureServiceRunning(context)
        val repo = SonosRepository.getInstance(context)
        if (!canDispatch(repo, repo.widgetState.value.capabilities.canPlayPause, "Play/pause", parameters)) return
        HapticHelper.playConfirm(context)
        repo.togglePlayPause()
    }
}

class NextTrackAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        Log.d(TAG, "NextTrackAction triggered")
        ensureServiceRunning(context)
        val repo = SonosRepository.getInstance(context)
        if (!canDispatch(repo, repo.widgetState.value.capabilities.canNext, "Next", parameters)) return
        HapticHelper.playClick(context)
        repo.next()
    }
}

class PreviousTrackAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        Log.d(TAG, "PreviousTrackAction triggered")
        ensureServiceRunning(context)
        val repo = SonosRepository.getInstance(context)
        if (!canDispatch(repo, repo.widgetState.value.capabilities.canPrevious, "Previous", parameters)) return
        HapticHelper.playClick(context)
        repo.previous()
    }
}

class ToggleShuffleAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        Log.d(TAG, "ToggleShuffleAction triggered")
        ensureServiceRunning(context)
        val repo = SonosRepository.getInstance(context)
        if (!canDispatch(repo, repo.widgetState.value.capabilities.canShuffle, "Shuffle", parameters)) return
        HapticHelper.playClick(context)
        repo.toggleShuffle()
    }
}

class CycleRepeatAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        Log.d(TAG, "CycleRepeatAction triggered")
        ensureServiceRunning(context)
        val repo = SonosRepository.getInstance(context)
        if (!canDispatch(repo, repo.widgetState.value.capabilities.canRepeat, "Repeat", parameters)) return
        HapticHelper.playClick(context)
        repo.cycleRepeatMode()
    }
}

// ──────────────────────────────────────────────
// Volume & Seek
// ──────────────────────────────────────────────

class VolumeUpAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        Log.d(TAG, "VolumeUpAction triggered")
        ensureServiceRunning(context)
        val repo = SonosRepository.getInstance(context)
        if (!canDispatch(repo, repo.widgetState.value.capabilities.canChangeVolume, "Volume up", parameters)) return
        HapticHelper.playRamp(context)
        repo.adjustVolume(5)
    }
}

class VolumeDownAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        Log.d(TAG, "VolumeDownAction triggered")
        ensureServiceRunning(context)
        val repo = SonosRepository.getInstance(context)
        if (!canDispatch(repo, repo.widgetState.value.capabilities.canChangeVolume, "Volume down", parameters)) return
        HapticHelper.playRamp(context)
        repo.adjustVolume(-5)
    }
}

class ToggleMuteAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        Log.d(TAG, "ToggleMuteAction triggered")
        ensureServiceRunning(context)
        val repo = SonosRepository.getInstance(context)
        if (!canDispatch(repo, repo.widgetState.value.capabilities.canMute, "Mute", parameters)) return
        HapticHelper.playClick(context)
        repo.setMute(!repo.widgetState.value.volumeMuted)
    }
}

class SeekBackAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        Log.d(TAG, "SeekBackAction triggered")
        ensureServiceRunning(context)
        val repo = SonosRepository.getInstance(context)
        if (!canDispatch(repo, repo.widgetState.value.capabilities.canSeek, "Seek back", parameters)) return
        val track = repo.widgetState.value.currentTrack
        if (track.durationMs <= 0L) return
        HapticHelper.playClick(context)
        repo.seek((track.elapsedMs - SEEK_STEP_MS).coerceAtLeast(0L))
    }
}

class SeekForwardAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        Log.d(TAG, "SeekForwardAction triggered")
        ensureServiceRunning(context)
        val repo = SonosRepository.getInstance(context)
        if (!canDispatch(repo, repo.widgetState.value.capabilities.canSeek, "Seek forward", parameters)) return
        val track = repo.widgetState.value.currentTrack
        if (track.durationMs <= 0L) return
        HapticHelper.playClick(context)
        repo.seek((track.elapsedMs + SEEK_STEP_MS).coerceAtMost(track.durationMs))
    }
}

// ──────────────────────────────────────────────
// Room selection, Queue, Favorites, and Discovery
// ──────────────────────────────────────────────

class SwitchZoneAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val zoneId = parameters[ZONE_ID_KEY] ?: run {
            Log.w(TAG, "SwitchZoneAction: missing zone_id parameter")
            return
        }
        Log.d(TAG, "SwitchZoneAction triggered for zone: $zoneId")
        ensureServiceRunning(context)

        // Close the room selector immediately on the tapped widget.
        updateAppWidgetState(context, glanceId) { prefs ->
            prefs[SHOW_ROOM_SELECTOR_KEY] = false
        }

        val repo = SonosRepository.getInstance(context)
        if (!canDispatch(repo, repo.widgetState.value.zones.any { it.id == zoneId }, "Room switch", parameters)) {
            SonosWidget().update(context, glanceId)
            return
        }
        HapticHelper.playConfirm(context)
        repo.switchZone(zoneId)
    }
}

class JumpToQueueItemAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val trackNr = parameters[QUEUE_TRACK_NR_KEY] ?: run {
            Log.w(TAG, "JumpToQueueItemAction: missing queue_track_nr parameter")
            return
        }
        Log.d(TAG, "JumpToQueueItemAction triggered for track #$trackNr")
        ensureServiceRunning(context)
        val repo = SonosRepository.getInstance(context)
        if (!canDispatch(repo, repo.widgetState.value.capabilities.canViewQueue, "Queue playback", parameters)) return
        HapticHelper.playClick(context)
        repo.playQueueItem(trackNr)
    }
}

class PlayFavoriteAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val favoriteId = parameters[FAVORITE_ID_KEY] ?: run {
            Log.w(TAG, "PlayFavoriteAction: missing favorite_id parameter")
            return
        }
        Log.d(TAG, "PlayFavoriteAction triggered for $favoriteId")
        ensureServiceRunning(context)
        val repo = SonosRepository.getInstance(context)
        repo.prepareForFavorite()
        if (!canDispatch(repo, repo.widgetState.value.capabilities.canPlayFavorites, "Favorite playback", parameters)) return
        HapticHelper.playConfirm(context)
        repo.playFavorite(favoriteId, parameters[FAVORITE_TITLE_KEY])
    }
}

class FindPlayingAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        Log.d(TAG, "FindPlayingAction triggered")
        ensureServiceRunning(context)
        HapticHelper.playConfirm(context)
        SonosRepository.getInstance(context).findPlayingNow()
    }
}

// ──────────────────────────────────────────────
// Deep links & per-widget UI toggles
// ──────────────────────────────────────────────

class OpenSonosAppAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        Log.d(TAG, "OpenSonosAppAction triggered")
        HapticHelper.playConfirm(context)
        if (!SonosAppLauncher.launchSonosApp(context)) {
            try {
                context.startActivity(Intent(context, SonosCompanionActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    putExtra(SonosCompanionActivity.EXTRA_SONOS_APP_UNAVAILABLE, true)
                })
            } catch (e: Exception) {
                Log.e(TAG, "Failed to open companion explanation", e)
            }
        }
    }
}

class ToggleRoomSelectorAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        HapticHelper.playClick(context)
        updateAppWidgetState(context, glanceId) { prefs ->
            prefs[SHOW_ROOM_SELECTOR_KEY] = !(prefs[SHOW_ROOM_SELECTOR_KEY] ?: false)
        }
        SonosWidget().update(context, glanceId)
    }
}

class OpenRoomChooserAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        HapticHelper.playClick(context)
        try {
            context.startActivity(Intent(context, SonosCompanionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra(SonosCompanionActivity.EXTRA_ROOM_CHOOSER, true)
            })
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open room chooser", e)
        }
    }
}

class SelectSecondarySectionAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val section = parameters[SECONDARY_SECTION_PARAMETER_KEY] ?: return
        if (section !in setOf(SECONDARY_SECTION_UP_NEXT, SECONDARY_SECTION_FAVORITES)) return
        HapticHelper.playClick(context)
        updateAppWidgetState(context, glanceId) { prefs ->
            prefs[SECONDARY_SECTION_KEY] = section
        }
        SonosWidget().update(context, glanceId)
    }
}

class OpenGroupingEditorAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val state = SonosRepository.getInstance(context).widgetState.value
        if (state.connectionMode == ConnectionMode.CLOUD || !state.capabilities.canGroup) return
        HapticHelper.playClick(context)
        val selected = state.zones.filter { it.groupId == state.activeZone.groupId }.map { it.id }.toSet()
        updateAppWidgetState(context, glanceId) { prefs ->
            prefs[SHOW_GROUPING_EDITOR_KEY] = true
            prefs[GROUPING_DRAFT_KEY] = selected
            prefs[GROUPING_DRAFT_TARGET_KEY] = state.activeZone.id
        }
        SonosWidget().update(context, glanceId)
    }
}

class ToggleGroupingDraftAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        val speakerId = parameters[SPEAKER_UUID_KEY] ?: return
        HapticHelper.playClick(context)
        updateAppWidgetState(context, glanceId) { prefs ->
            if (prefs[GROUPING_DRAFT_TARGET_KEY].isNullOrBlank()) return@updateAppWidgetState
            val draft = (prefs[GROUPING_DRAFT_KEY] ?: emptySet()).toMutableSet()
            if (!draft.add(speakerId)) draft.remove(speakerId)
            prefs[GROUPING_DRAFT_KEY] = draft
        }
        SonosWidget().update(context, glanceId)
    }
}

class CancelGroupingEditorAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        HapticHelper.playClick(context)
        updateAppWidgetState(context, glanceId) { prefs ->
            prefs[SHOW_GROUPING_EDITOR_KEY] = false
            prefs.remove(GROUPING_DRAFT_KEY)
            prefs.remove(GROUPING_DRAFT_TARGET_KEY)
        }
        SonosWidget().update(context, glanceId)
    }
}

class ApplyGroupingDraftAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        ensureServiceRunning(context)
        val prefs: Preferences = getAppWidgetState(context, PreferencesGlanceStateDefinition, glanceId)
        val targetId = prefs[GROUPING_DRAFT_TARGET_KEY] ?: return
        val draft = prefs[GROUPING_DRAFT_KEY] ?: emptySet()
        HapticHelper.playConfirm(context)
        val applied = SonosRepository.getInstance(context).applyGroupingDraft(draft, targetId)
        if (applied) {
            updateAppWidgetState(context, glanceId) { editable ->
                editable[SHOW_GROUPING_EDITOR_KEY] = false
                editable.remove(GROUPING_DRAFT_KEY)
                editable.remove(GROUPING_DRAFT_TARGET_KEY)
            }
            SonosWidget().update(context, glanceId)
        }
    }
}

class RefreshStatusAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        ensureServiceRunning(context)
        HapticHelper.playConfirm(context)
        SonosRepository.getInstance(context).pollAndUpdate()
    }
}

class ToggleFavoritesAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        HapticHelper.playClick(context)
        val key = booleanPreferencesKey("show_favorites")
        updateAppWidgetState(context, glanceId) { prefs ->
            prefs[key] = !(prefs[key] ?: true)
        }
        SonosWidget().update(context, glanceId)
    }
}
