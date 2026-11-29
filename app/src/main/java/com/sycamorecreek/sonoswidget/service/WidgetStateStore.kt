package com.sycamorecreek.sonoswidget.service

import android.content.Context
import android.os.SystemClock
import android.util.Log
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.state.updateAppWidgetState
import com.sycamorecreek.sonoswidget.widget.ConnectionMode
import com.sycamorecreek.sonoswidget.widget.GROUPING_DRAFT_KEY
import com.sycamorecreek.sonoswidget.widget.GROUPING_DRAFT_TARGET_KEY
import com.sycamorecreek.sonoswidget.widget.Favorite
import com.sycamorecreek.sonoswidget.widget.QueueItem
import com.sycamorecreek.sonoswidget.widget.PlaybackState
import com.sycamorecreek.sonoswidget.widget.PendingWidgetOperation
import com.sycamorecreek.sonoswidget.widget.RepeatMode
import com.sycamorecreek.sonoswidget.widget.SonosWidget
import com.sycamorecreek.sonoswidget.widget.SonosWidgetState
import com.sycamorecreek.sonoswidget.widget.SHOW_GROUPING_EDITOR_KEY
import com.sycamorecreek.sonoswidget.widget.Track
import com.sycamorecreek.sonoswidget.widget.WidgetColorPalette
import com.sycamorecreek.sonoswidget.widget.WidgetCapabilities
import com.sycamorecreek.sonoswidget.widget.WidgetOperationPhase
import com.sycamorecreek.sonoswidget.widget.WidgetOperationType
import com.sycamorecreek.sonoswidget.widget.Zone
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * Bridge between the PlaybackService and the Glance widget.
 *
 * Serializes [SonosWidgetState] to JSON, stores it in Glance's
 * Preferences DataStore, and triggers widget refresh on all instances.
 *
 * Uses a single JSON string preference key to avoid the complexity
 * of flattening nested objects into individual preference keys.
 */
object WidgetStateStore {

    private const val TAG = "WidgetStateStore"

    /** Glance Preferences key holding the serialized widget state JSON. */
    val STATE_KEY = stringPreferencesKey("sonos_widget_state")
    /** Compact key storing the last active zone ID so pushState avoids deserializing full JSON. */
    private val LAST_TARGET_ZONE_ID_KEY = stringPreferencesKey("last_target_zone_id")

    @Volatile private var lastPublishedVisible: SonosWidgetState? = null
    @Volatile private var lastPublishedGlanceIds: Set<androidx.glance.GlanceId> = emptySet()

    /**
     * Identifies the process that published a state.
     *
     * A pending operation is a request held in memory by the process that
     * started it. Once that process is gone the request can no longer complete,
     * fail or be cancelled, so a later process must not render it as still in
     * flight — the widget would show "Switching room" until the next poll,
     * which after an idle teardown can be fifteen minutes away.
     */
    private val sessionId: String = UUID.randomUUID().toString()

    /**
     * Produces a canonical state containing only fields that can affect widget
     * rendering, stripping poll-only timestamps so unchanged states can skip
     * redundant DataStore writes and Glance RemoteViews IPC.
     */
    internal fun visibleStateOf(state: SonosWidgetState): SonosWidgetState {
        val normalizedTrack = if (state.currentTrack.durationMs <= 0L) {
            state.currentTrack.copy(elapsedMs = 0L)
        } else {
            state.currentTrack
        }
        return state.copy(
            currentTrack = normalizedTrack,
            lastUpdatedMs = 0L,
            lastEssentialRefreshMs = 0L
        )
    }

    /**
     * Pushes a new state to all widget instances and triggers refresh when the
     * visible widget state (or active widget set) has actually changed.
     */
    suspend fun pushState(context: Context, state: SonosWidgetState) {
        val startedAtMs = SystemClock.elapsedRealtime()
        val manager = GlanceAppWidgetManager(context)
        val glanceIds = manager.getGlanceIds(SonosWidget::class.java)

        if (glanceIds.isEmpty()) {
            Log.d(TAG, "No widget instances to update")
            return
        }

        val visible = visibleStateOf(state)
        val glanceIdSet = glanceIds.toSet()
        if (visible == lastPublishedVisible && glanceIdSet == lastPublishedGlanceIds) {
            return
        }

        val json = serialize(state)
        val widget = SonosWidget()
        var allSucceeded = true
        for (glanceId in glanceIds) {
            try {
                updateAppWidgetState(context, glanceId) { prefs ->
                    val previousTargetId = prefs[LAST_TARGET_ZONE_ID_KEY]
                    // Group selection is per widget, but its destination is
                    // shared. Never allow a draft created for room A to be
                    // applied after the shared target has moved to room B.
                    if (!previousTargetId.isNullOrBlank() &&
                        previousTargetId != state.activeZone.id
                    ) {
                        prefs[SHOW_GROUPING_EDITOR_KEY] = false
                        prefs.remove(GROUPING_DRAFT_KEY)
                        prefs.remove(GROUPING_DRAFT_TARGET_KEY)
                    }
                    prefs[STATE_KEY] = json
                    prefs[LAST_TARGET_ZONE_ID_KEY] = state.activeZone.id
                }
                widget.update(context, glanceId)
            } catch (e: Exception) {
                allSucceeded = false
                Log.e(TAG, "Failed to update widget $glanceId", e)
            }
        }

        if (allSucceeded) {
            lastPublishedVisible = visible
            lastPublishedGlanceIds = glanceIdSet
        }

        Log.d(
            TAG,
            "Widget publication requested for ${glanceIds.size} instance(s) in " +
                "${SystemClock.elapsedRealtime() - startedAtMs}ms; playback=${state.playbackState}"
        )
    }

    // ──────────────────────────────────────────────
    // Serialization: SonosWidgetState ↔ JSON
    //
    // Uses Android's built-in JSONObject to avoid
    // adding kotlinx.serialization as a dependency.
    // ──────────────────────────────────────────────

    fun serialize(state: SonosWidgetState): String {
        return JSONObject().apply {
            put("playbackState", state.playbackState.name)
            put("currentTrack", serializeTrack(state.currentTrack))
            put("activeZone", serializeZone(state.activeZone))
            put("volume", state.volume)
            put("zones", JSONArray().apply {
                state.zones.forEach { put(serializeZone(it)) }
            })
            put("queue", JSONArray().apply {
                state.queue.forEach { put(serializeQueueItem(it)) }
            })
            put("favorites", JSONArray().apply {
                state.favorites.forEach { put(serializeFavorite(it)) }
            })
            put("quickPlay", JSONArray().apply {
                state.quickPlay.forEach { put(serializeFavorite(it)) }
            })
            put("currentSource", state.currentSource)
            put("connectionMode", state.connectionMode.name)
            put("shuffleEnabled", state.shuffleEnabled)
            put("repeatMode", state.repeatMode.name)
            put("colorPalette", serializeColorPalette(state.colorPalette))
            put("artworkVersion", state.artworkVersion ?: JSONObject.NULL)
            put("volumeMuted", state.volumeMuted)
            put("isReconnecting", state.isReconnecting)
            put("isRateLimited", state.isRateLimited)
            put("isOffline", state.isOffline)
            put("isUpdating", state.isUpdating)
            put("pendingOperations", JSONArray().apply {
                state.pendingOperations.forEach { put(serializeOperation(it)) }
            })
            put("capabilities", serializeCapabilities(state.capabilities))
            put("lastEssentialRefreshMs", state.lastEssentialRefreshMs)
            put("isContentStale", state.isContentStale)
            put("errorMessage", state.errorMessage ?: JSONObject.NULL)
            put("showPermissionHint", state.showPermissionHint)
            put("offlineSpeakerIds", JSONArray().apply {
                state.offlineSpeakerIds.forEach { put(it) }
            })
            put("lastUpdatedMs", state.lastUpdatedMs)
            put("sessionId", sessionId)
        }.toString()
    }

    /**
     * Decodes state for an existing widget render (round-trip fidelity for tests/fixtures).
     */
    fun deserialize(json: String): SonosWidgetState = parseState(json).first

    private fun parseState(json: String): Pair<SonosWidgetState, String?> {
        return try {
            val obj = JSONObject(json)
            val state = SonosWidgetState(
                playbackState = enumOrNull<PlaybackState>(
                    obj.optString("playbackState", "STOPPED")
                ) ?: PlaybackState.STOPPED,
                currentTrack = deserializeTrack(obj.optJSONObject("currentTrack")),
                activeZone = deserializeZone(obj.optJSONObject("activeZone")),
                volume = obj.optInt("volume", 50),
                zones = deserializeZoneList(obj.optJSONArray("zones")),
                queue = deserializeQueueList(obj.optJSONArray("queue")),
                favorites = deserializeFavoriteList(obj.optJSONArray("favorites")),
                quickPlay = deserializeFavoriteList(obj.optJSONArray("quickPlay")),
                currentSource = obj.optString("currentSource", ""),
                connectionMode = enumOrNull<ConnectionMode>(
                    obj.optString("connectionMode", "DISCONNECTED")
                ) ?: ConnectionMode.DISCONNECTED,
                shuffleEnabled = obj.optBoolean("shuffleEnabled", false),
                repeatMode = enumOrNull<RepeatMode>(
                    obj.optString("repeatMode", "NONE")
                ) ?: RepeatMode.NONE,
                colorPalette = deserializeColorPalette(obj.optJSONObject("colorPalette")),
                artworkVersion = if (obj.isNull("artworkVersion")) null else obj.optString("artworkVersion"),
                volumeMuted = obj.optBoolean("volumeMuted", false),
                isReconnecting = obj.optBoolean("isReconnecting", false),
                isRateLimited = obj.optBoolean("isRateLimited", false),
                isOffline = obj.optBoolean("isOffline", false),
                isUpdating = obj.optBoolean("isUpdating", false),
                pendingOperations = deserializeOperations(obj.optJSONArray("pendingOperations")),
                capabilities = deserializeCapabilities(obj.optJSONObject("capabilities")),
                lastEssentialRefreshMs = obj.optLong("lastEssentialRefreshMs", 0L),
                isContentStale = obj.optBoolean("isContentStale", false),
                errorMessage = if (obj.isNull("errorMessage")) null else obj.optString("errorMessage"),
                showPermissionHint = obj.optBoolean("showPermissionHint", false),
                offlineSpeakerIds = deserializeStringSet(obj.optJSONArray("offlineSpeakerIds")),
                lastUpdatedMs = obj.optLong("lastUpdatedMs", 0L)
            )
            val publisherSession = obj.optString("sessionId").takeIf { it.isNotEmpty() }
            state to publisherSession
        } catch (e: Exception) {
            Log.e(TAG, "Failed to deserialize widget state", e)
            SonosWidgetState() to null
        }
    }

    private fun serializeTrack(track: Track): JSONObject = JSONObject().apply {
        put("name", track.name)
        put("artist", track.artist)
        put("album", track.album)
        put("artUrl", track.artUrl ?: JSONObject.NULL)
        put("durationMs", track.durationMs)
        put("elapsedMs", track.elapsedMs)
    }

    private fun deserializeTrack(obj: JSONObject?): Track {
        if (obj == null) return Track()
        return Track(
            name = obj.optString("name", ""),
            artist = obj.optString("artist", ""),
            album = obj.optString("album", ""),
            artUrl = if (obj.isNull("artUrl")) null else obj.optString("artUrl"),
            durationMs = obj.optLong("durationMs", 0L),
            elapsedMs = obj.optLong("elapsedMs", 0L)
        )
    }

    private fun serializeZone(zone: Zone): JSONObject = JSONObject().apply {
        put("id", zone.id)
        put("displayName", zone.displayName)
        put("groupId", zone.groupId ?: JSONObject.NULL)
        put("isGroupCoordinator", zone.isGroupCoordinator)
    }

    private fun deserializeZone(obj: JSONObject?): Zone {
        if (obj == null) return Zone()
        return Zone(
            id = obj.optString("id", ""),
            displayName = obj.optString("displayName", ""),
            groupId = if (obj.isNull("groupId")) null else obj.optString("groupId"),
            isGroupCoordinator = obj.optBoolean("isGroupCoordinator", false)
        )
    }

    private fun deserializeZoneList(arr: JSONArray?): List<Zone> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).map { i ->
            deserializeZone(arr.optJSONObject(i))
        }
    }

    private fun serializeQueueItem(item: QueueItem): JSONObject = JSONObject().apply {
        put("trackName", item.trackName)
        put("artist", item.artist)
        put("thumbnailUrl", item.thumbnailUrl ?: JSONObject.NULL)
        put("position", item.position)
    }

    private fun deserializeQueueItem(obj: JSONObject?): QueueItem {
        if (obj == null) return QueueItem()
        return QueueItem(
            trackName = obj.optString("trackName", ""),
            artist = obj.optString("artist", ""),
            thumbnailUrl = if (obj.isNull("thumbnailUrl")) null else obj.optString("thumbnailUrl"),
            position = obj.optInt("position", 0)
        )
    }

    private fun deserializeQueueList(arr: JSONArray?): List<QueueItem> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).map { i ->
            deserializeQueueItem(arr.optJSONObject(i))
        }
    }

    private fun deserializeStringSet(arr: JSONArray?): Set<String> {
        if (arr == null) return emptySet()
        return (0 until arr.length()).mapNotNull { i -> arr.optString(i, null) }.toSet()
    }

    private fun serializeFavorite(fav: Favorite): JSONObject = JSONObject().apply {
        put("id", fav.id)
        put("title", fav.title)
        put("artUrl", fav.artUrl ?: JSONObject.NULL)
    }

    private fun deserializeFavorite(obj: JSONObject?): Favorite {
        if (obj == null) return Favorite()
        return Favorite(
            id = obj.optString("id", ""),
            title = obj.optString("title", ""),
            artUrl = if (obj.isNull("artUrl")) null else obj.optString("artUrl")
        )
    }

    private fun deserializeFavoriteList(arr: JSONArray?): List<Favorite> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).map { i ->
            deserializeFavorite(arr.optJSONObject(i))
        }
    }

    private fun serializeColorPalette(palette: WidgetColorPalette): JSONObject =
        JSONObject().apply {
            put("background", palette.background)
            put("accent", palette.accent)
        }

    private fun deserializeColorPalette(obj: JSONObject?): WidgetColorPalette {
        if (obj == null) return WidgetColorPalette()
        return WidgetColorPalette(
            background = obj.optString("background", "#1E1E2E"),
            accent = obj.optString("accent", "#6C63FF")
        )
    }

    private fun serializeOperation(operation: PendingWidgetOperation): JSONObject = JSONObject().apply {
        put("id", operation.id)
        put("type", operation.type.name)
        put("targetId", operation.targetId)
        put("affectedField", operation.affectedField)
        put("startedAtMs", operation.startedAtMs)
        put("phase", operation.phase.name)
    }

    private fun deserializeOperations(arr: JSONArray?): List<PendingWidgetOperation> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { index ->
            val obj = arr.optJSONObject(index) ?: return@mapNotNull null
            val id = obj.optString("id", "")
            if (id.isBlank()) return@mapNotNull null
            val type = enumOrNull<WidgetOperationType>(obj.optString("type")) ?: return@mapNotNull null
            val phase = enumOrNull<WidgetOperationPhase>(obj.optString("phase")) ?: return@mapNotNull null
            PendingWidgetOperation(
                id = id,
                type = type,
                targetId = obj.optString("targetId", ""),
                affectedField = obj.optString("affectedField", ""),
                startedAtMs = obj.optLong("startedAtMs", 0L),
                phase = phase
            )
        }
    }

    /**
     * Decodes state for the widget to render in a single JSON pass.
     *
     * Within the publishing process this keeps pending operations, so ordinary
     * re-renders during a slow favorite or grouping request still show their
     * feedback. State left behind by an earlier process drops pending operations
     * so stale banners can never outlive the process that started them.
     */
    fun deserializeForDisplay(json: String): SonosWidgetState {
        val (state, publisherSession) = parseState(json)
        if (state.pendingOperations.isEmpty()) return state
        return if (publisherSession == sessionId) {
            state
        } else {
            state.copy(pendingOperations = emptyList())
        }
    }

    private fun serializeCapabilities(capabilities: WidgetCapabilities): JSONObject = JSONObject().apply {
        put("canPlayPause", capabilities.canPlayPause)
        put("canPrevious", capabilities.canPrevious)
        put("canNext", capabilities.canNext)
        put("canSeek", capabilities.canSeek)
        put("canMute", capabilities.canMute)
        put("canChangeVolume", capabilities.canChangeVolume)
        put("canShuffle", capabilities.canShuffle)
        put("canRepeat", capabilities.canRepeat)
        put("canViewQueue", capabilities.canViewQueue)
        put("canPlayFavorites", capabilities.canPlayFavorites)
        put("canGroup", capabilities.canGroup)
    }

    private fun deserializeCapabilities(obj: JSONObject?): WidgetCapabilities {
        if (obj == null) return WidgetCapabilities()
        return WidgetCapabilities(
            canPlayPause = obj.optBoolean("canPlayPause", false),
            canPrevious = obj.optBoolean("canPrevious", false),
            canNext = obj.optBoolean("canNext", false),
            canSeek = obj.optBoolean("canSeek", false),
            canMute = obj.optBoolean("canMute", false),
            canChangeVolume = obj.optBoolean("canChangeVolume", false),
            canShuffle = obj.optBoolean("canShuffle", false),
            canRepeat = obj.optBoolean("canRepeat", false),
            canViewQueue = obj.optBoolean("canViewQueue", false),
            canPlayFavorites = obj.optBoolean("canPlayFavorites", false),
            canGroup = obj.optBoolean("canGroup", false)
        )
    }

    private inline fun <reified T : Enum<T>> enumOrNull(value: String): T? =
        enumValues<T>().firstOrNull { it.name == value }
}
