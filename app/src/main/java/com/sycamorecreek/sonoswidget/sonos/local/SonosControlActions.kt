package com.sycamorecreek.sonoswidget.sonos.local

import android.util.Log
import kotlinx.coroutines.delay

/** Outcome for a user command once the SOAP transport has been interpreted. */
enum class CommandTransportOutcome {
    ACKNOWLEDGED,
    REJECTED,
    UNKNOWN;

    val isAcknowledged: Boolean get() = this == ACKNOWLEDGED
}

/** Maps the SOAP boundary without losing a timeout/lost-response outcome. */
internal fun commandOutcomeFor(result: SonosSoapClient.CallResult): CommandTransportOutcome = when (result) {
    is SonosSoapClient.CallResult.Success -> CommandTransportOutcome.ACKNOWLEDGED
    is SonosSoapClient.CallResult.Rejected -> CommandTransportOutcome.REJECTED
    SonosSoapClient.CallResult.Unknown -> CommandTransportOutcome.UNKNOWN
}

/**
 * High-level typed wrappers for Sonos UPnP SOAP actions.
 *
 * Each method invokes [SonosSoapClient] with the correct service, action name,
 * and parameters, then parses the XML response into a typed model from [SoapModels].
 *
 * Covers the three UPnP services needed for widget playback control:
 *   - AVTransport:      play/pause/stop/skip, transport & position state
 *   - RenderingControl: volume & mute
 *   - ZoneGroupTopology: zone/group membership
 *
 * All methods are suspend functions safe to call from any coroutine scope.
 * Network errors return null; callers should handle gracefully.
 */
class SonosControlActions(
    private val soapClient: SonosSoapClient = SonosSoapClient()
) {

    companion object {
        private const val TAG = "SonosControlActions"
        private const val INSTANCE_ID = "0"
        private const val FAVORITE_CONFIRM_ATTEMPTS = 3
        private const val FAVORITE_CONFIRM_INTERVAL_MS = 1_000L
    }

    // ──────────────────────────────────────────────
    // AVTransport — Transport commands
    // ──────────────────────────────────────────────

    /** Start or resume playback. */
    suspend fun play(ip: String, port: Int = 1400): Boolean = playOutcome(ip, port).isAcknowledged
    suspend fun playOutcome(ip: String, port: Int = 1400): CommandTransportOutcome =
        invokeSimpleOutcome(ip, port, SonosSoapClient.Service.AV_TRANSPORT, "Play",
            listOf("InstanceID" to INSTANCE_ID, "Speed" to "1"))

    /** Pause playback. */
    suspend fun pause(ip: String, port: Int = 1400): Boolean = pauseOutcome(ip, port).isAcknowledged
    suspend fun pauseOutcome(ip: String, port: Int = 1400): CommandTransportOutcome =
        invokeSimpleOutcome(ip, port, SonosSoapClient.Service.AV_TRANSPORT, "Pause",
            listOf("InstanceID" to INSTANCE_ID))

    /** Stop playback entirely. */
    suspend fun stop(ip: String, port: Int = 1400): Boolean =
        invokeSimple(ip, port, SonosSoapClient.Service.AV_TRANSPORT, "Stop",
            listOf("InstanceID" to INSTANCE_ID))

    /** Skip to the next track. */
    suspend fun next(ip: String, port: Int = 1400): Boolean = nextOutcome(ip, port).isAcknowledged
    suspend fun nextOutcome(ip: String, port: Int = 1400): CommandTransportOutcome =
        invokeSimpleOutcome(ip, port, SonosSoapClient.Service.AV_TRANSPORT, "Next",
            listOf("InstanceID" to INSTANCE_ID))

    /** Skip to the previous track. */
    suspend fun previous(ip: String, port: Int = 1400): Boolean = previousOutcome(ip, port).isAcknowledged
    suspend fun previousOutcome(ip: String, port: Int = 1400): CommandTransportOutcome =
        invokeSimpleOutcome(ip, port, SonosSoapClient.Service.AV_TRANSPORT, "Previous",
            listOf("InstanceID" to INSTANCE_ID))

    /**
     * Seek to a position within the current track.
     * @param positionMs Target position in milliseconds
     */
    suspend fun seek(ip: String, port: Int = 1400, positionMs: Long): Boolean =
        seekOutcome(ip, port, positionMs).isAcknowledged
    suspend fun seekOutcome(ip: String, port: Int = 1400, positionMs: Long): CommandTransportOutcome =
        invokeSimpleOutcome(ip, port, SonosSoapClient.Service.AV_TRANSPORT, "Seek",
            listOf(
                "InstanceID" to INSTANCE_ID,
                "Unit" to "REL_TIME",
                "Target" to formatMsToDuration(positionMs)
            ))

    // ──────────────────────────────────────────────
    // AVTransport — Play mode (shuffle/repeat)
    // ──────────────────────────────────────────────

    /**
     * Sets the play mode (combination of shuffle and repeat state).
     *
     * Valid Sonos play modes:
     *   - NORMAL, REPEAT_ALL, REPEAT_ONE
     *   - SHUFFLE_NOREPEAT, SHUFFLE, SHUFFLE_REPEAT_ONE
     */
    suspend fun setPlayMode(ip: String, port: Int = 1400, playMode: String): Boolean =
        invokeSimple(ip, port, SonosSoapClient.Service.AV_TRANSPORT, "SetPlayMode",
            listOf("InstanceID" to INSTANCE_ID, "NewPlayMode" to playMode))

    /**
     * Gets the current transport settings including play mode.
     * Returns null if the request fails.
     */
    suspend fun getTransportSettings(ip: String, port: Int = 1400): TransportSettings? {
        val xml = soapClient.invoke(
            ip, port,
            SonosSoapClient.Service.AV_TRANSPORT,
            "GetTransportSettings",
            listOf("InstanceID" to INSTANCE_ID)
        ) ?: return null

        return try {
            TransportSettings(
                playMode = SonosXmlParser.extractTagValue(xml, "PlayMode") ?: "NORMAL"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse GetTransportSettings", e)
            null
        }
    }

    // ──────────────────────────────────────────────
    // AVTransport — State queries
    // ──────────────────────────────────────────────

    /**
     * Gets the current transport state (playing, paused, stopped, etc.).
     * Returns null if the request fails.
     */
    suspend fun getTransportInfo(ip: String, port: Int = 1400): TransportInfo? {
        val xml = soapClient.invoke(
            ip, port,
            SonosSoapClient.Service.AV_TRANSPORT,
            "GetTransportInfo",
            listOf("InstanceID" to INSTANCE_ID)
        ) ?: return null

        return try {
            val tags = SonosXmlParser.extractTags(
                xml,
                setOf("CurrentTransportState", "CurrentTransportStatus", "CurrentSpeed")
            )
            TransportInfo(
                state = tags["CurrentTransportState"] ?: "STOPPED",
                status = tags["CurrentTransportStatus"] ?: "OK",
                speed = tags["CurrentSpeed"] ?: "1"
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse GetTransportInfo", e)
            null
        }
    }

    /**
     * Gets the current track position, duration, and metadata.
     * Returns null if the request fails.
     */
    suspend fun getPositionInfo(ip: String, port: Int = 1400): PositionInfo? {
        val xml = soapClient.invoke(
            ip, port,
            SonosSoapClient.Service.AV_TRANSPORT,
            "GetPositionInfo",
            listOf("InstanceID" to INSTANCE_ID)
        ) ?: return null

        return try {
            val tags = SonosXmlParser.extractTags(
                xml,
                setOf("Track", "TrackDuration", "TrackURI", "RelTime", "TrackMetaData")
            )
            val trackMetaData = tags["TrackMetaData"]
            val metadata = if (!trackMetaData.isNullOrBlank() &&
                trackMetaData != "NOT_IMPLEMENTED"
            ) {
                SonosXmlParser.parseDidlLite(trackMetaData)
            } else null

            PositionInfo(
                trackNum = tags["Track"]?.toIntOrNull() ?: 0,
                trackDuration = tags["TrackDuration"] ?: "0:00:00",
                trackUri = tags["TrackURI"] ?: "",
                relTime = tags["RelTime"] ?: "0:00:00",
                metadata = metadata
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse GetPositionInfo", e)
            null
        }
    }

    /**
     * Gets media info including number of tracks in the queue.
     * Returns null if the request fails.
     */
    suspend fun getMediaInfo(ip: String, port: Int = 1400): MediaInfo? {
        val xml = soapClient.invoke(
            ip, port,
            SonosSoapClient.Service.AV_TRANSPORT,
            "GetMediaInfo",
            listOf("InstanceID" to INSTANCE_ID)
        ) ?: return null

        return try {
            val tags = SonosXmlParser.extractTags(
                xml,
                setOf("NrTracks", "CurrentURI", "CurrentURIMetaData")
            )
            val metaData = tags["CurrentURIMetaData"]
            val metadata = if (!metaData.isNullOrBlank() &&
                metaData != "NOT_IMPLEMENTED"
            ) {
                SonosXmlParser.parseDidlLite(metaData)
            } else null

            MediaInfo(
                nrTracks = tags["NrTracks"]?.toIntOrNull() ?: 0,
                currentUri = tags["CurrentURI"] ?: "",
                metadata = metadata
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse GetMediaInfo", e)
            null
        }
    }

    // ──────────────────────────────────────────────
    // RenderingControl — Volume & Mute
    // ──────────────────────────────────────────────

    /**
     * Gets the current volume level (0–100).
     * Returns null if the request fails.
     */
    suspend fun getVolume(ip: String, port: Int = 1400): VolumeInfo? {
        val xml = soapClient.invoke(
            ip, port,
            SonosSoapClient.Service.RENDERING_CONTROL,
            "GetVolume",
            listOf("InstanceID" to INSTANCE_ID, "Channel" to "Master")
        ) ?: return null

        return try {
            val vol = SonosXmlParser.extractTagValue(xml, "CurrentVolume")?.toIntOrNull() ?: 0
            VolumeInfo(volume = vol.coerceIn(0, 100))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse GetVolume", e)
            null
        }
    }

    /**
     * Sets the volume level (0–100).
     * @param volume Desired volume level, clamped to 0–100
     */
    suspend fun setVolume(ip: String, port: Int = 1400, volume: Int): Boolean =
        setVolumeOutcome(ip, port, volume).isAcknowledged
    suspend fun setVolumeOutcome(ip: String, port: Int = 1400, volume: Int): CommandTransportOutcome =
        invokeSimpleOutcome(ip, port, SonosSoapClient.Service.RENDERING_CONTROL, "SetVolume",
            listOf(
                "InstanceID" to INSTANCE_ID,
                "Channel" to "Master",
                "DesiredVolume" to volume.coerceIn(0, 100).toString()
            ))

    /**
     * Gets the current mute state.
     * Returns null if the request fails.
     */
    suspend fun getMute(ip: String, port: Int = 1400): MuteInfo? {
        val xml = soapClient.invoke(
            ip, port,
            SonosSoapClient.Service.RENDERING_CONTROL,
            "GetMute",
            listOf("InstanceID" to INSTANCE_ID, "Channel" to "Master")
        ) ?: return null

        return try {
            val muted = SonosXmlParser.extractTagValue(xml, "CurrentMute") == "1"
            MuteInfo(muted = muted)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse GetMute", e)
            null
        }
    }

    /**
     * Sets the mute state.
     * @param muted true to mute, false to unmute
     */
    suspend fun setMute(ip: String, port: Int = 1400, muted: Boolean): Boolean =
        setMuteOutcome(ip, port, muted).isAcknowledged
    suspend fun setMuteOutcome(ip: String, port: Int = 1400, muted: Boolean): CommandTransportOutcome =
        invokeSimpleOutcome(ip, port, SonosSoapClient.Service.RENDERING_CONTROL, "SetMute",
            listOf(
                "InstanceID" to INSTANCE_ID,
                "Channel" to "Master",
                "DesiredMute" to if (muted) "1" else "0"
            ))

    // ──────────────────────────────────────────────
    // GroupRenderingControl — whole-group volume & mute
    //
    // Invoked on the group coordinator. Unlike RenderingControl these actions
    // take no Channel parameter and act on every speaker in the group at once
    // (SetGroupVolume scales each member proportionally).
    // ──────────────────────────────────────────────

    /**
     * Gets the current group volume (0–100), the average across grouped members.
     * Returns null if the request fails.
     */
    suspend fun getGroupVolume(ip: String, port: Int = 1400): VolumeInfo? {
        val xml = soapClient.invoke(
            ip, port,
            SonosSoapClient.Service.GROUP_RENDERING_CONTROL,
            "GetGroupVolume",
            listOf("InstanceID" to INSTANCE_ID)
        ) ?: return null

        return try {
            val vol = SonosXmlParser.extractTagValue(xml, "CurrentVolume")?.toIntOrNull() ?: 0
            VolumeInfo(volume = vol.coerceIn(0, 100))
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse GetGroupVolume", e)
            null
        }
    }

    /** Sets the group volume (0–100), scaling each member proportionally. */
    suspend fun setGroupVolume(ip: String, port: Int = 1400, volume: Int): Boolean =
        setGroupVolumeOutcome(ip, port, volume).isAcknowledged
    suspend fun setGroupVolumeOutcome(ip: String, port: Int = 1400, volume: Int): CommandTransportOutcome =
        invokeSimpleOutcome(ip, port, SonosSoapClient.Service.GROUP_RENDERING_CONTROL, "SetGroupVolume",
            listOf(
                "InstanceID" to INSTANCE_ID,
                "DesiredVolume" to volume.coerceIn(0, 100).toString()
            ))

    /**
     * Gets the current group mute state.
     * Returns null if the request fails.
     */
    suspend fun getGroupMute(ip: String, port: Int = 1400): MuteInfo? {
        val xml = soapClient.invoke(
            ip, port,
            SonosSoapClient.Service.GROUP_RENDERING_CONTROL,
            "GetGroupMute",
            listOf("InstanceID" to INSTANCE_ID)
        ) ?: return null

        return try {
            MuteInfo(muted = SonosXmlParser.extractTagValue(xml, "CurrentMute") == "1")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse GetGroupMute", e)
            null
        }
    }

    /** Sets the group mute state for the whole group. */
    suspend fun setGroupMute(ip: String, port: Int = 1400, muted: Boolean): Boolean =
        setGroupMuteOutcome(ip, port, muted).isAcknowledged
    suspend fun setGroupMuteOutcome(ip: String, port: Int = 1400, muted: Boolean): CommandTransportOutcome =
        invokeSimpleOutcome(ip, port, SonosSoapClient.Service.GROUP_RENDERING_CONTROL, "SetGroupMute",
            listOf(
                "InstanceID" to INSTANCE_ID,
                "DesiredMute" to if (muted) "1" else "0"
            ))

    // ──────────────────────────────────────────────
    // AVTransport — Speaker grouping
    // ──────────────────────────────────────────────

    /**
     * Adds a speaker to a group by setting its AVTransport URI to
     * `x-rincon:<coordinatorUuid>`. The speaker will join the
     * coordinator's group and play the same content in sync.
     *
     * @param ip IP of the speaker to be added (the "slave")
     * @param port Port of the speaker to be added
     * @param coordinatorUuid UUID of the group coordinator (e.g., "RINCON_xxx")
     */
    suspend fun addToGroup(
        ip: String,
        port: Int = 1400,
        coordinatorUuid: String
    ): Boolean = invokeSimple(
        ip, port,
        SonosSoapClient.Service.AV_TRANSPORT, "SetAVTransportURI",
        listOf(
            "InstanceID" to INSTANCE_ID,
            "CurrentURI" to "x-rincon:$coordinatorUuid",
            "CurrentURIMetaData" to ""
        )
    )

    /**
     * Removes a speaker from its current group, making it a standalone
     * coordinator of its own group.
     *
     * @param ip IP of the speaker to ungroup
     * @param port Port of the speaker to ungroup
     */
    suspend fun removeFromGroup(ip: String, port: Int = 1400): Boolean =
        invokeSimple(
            ip, port,
            SonosSoapClient.Service.AV_TRANSPORT,
            "BecomeCoordinatorOfStandaloneGroup",
            listOf("InstanceID" to INSTANCE_ID)
        )

    // ──────────────────────────────────────────────
    // AVTransport — Queue navigation
    // ──────────────────────────────────────────────

    /**
     * Seeks to a specific track in the queue by its 1-based position.
     *
     * Uses AVTransport:Seek with Unit=TRACK_NR, which causes the speaker
     * to jump to that queue position and start playing.
     *
     * @param trackNr 1-based track number in the queue
     */
    suspend fun seekToTrack(ip: String, port: Int = 1400, trackNr: Int): Boolean =
        invokeSimple(ip, port, SonosSoapClient.Service.AV_TRANSPORT, "Seek",
            listOf(
                "InstanceID" to INSTANCE_ID,
                "Unit" to "TRACK_NR",
                "Target" to trackNr.toString()
            ))

    // ──────────────────────────────────────────────
    // ContentDirectory — Queue browsing
    // ──────────────────────────────────────────────

    /**
     * Browses the Sonos queue (Q:0) via ContentDirectory:Browse.
     *
     * Returns up to [count] items starting at [startIndex].
     * Each item is parsed from the DIDL-Lite response.
     *
     * @param startIndex 0-based index to start browsing from
     * @param count Maximum number of items to return
     */
    suspend fun browseQueue(
        ip: String,
        port: Int = 1400,
        startIndex: Int = 0,
        count: Int = 20
    ): List<QueueItemInfo>? {
        val xml = soapClient.invoke(
            ip, port,
            SonosSoapClient.Service.CONTENT_DIRECTORY,
            "Browse",
            listOf(
                "ObjectID" to "Q:0",
                "BrowseFlag" to "BrowseDirectChildren",
                "Filter" to "*",
                "StartingIndex" to startIndex.toString(),
                "RequestedCount" to count.toString(),
                "SortCriteria" to ""
            )
        ) ?: return null

        return try {
            val resultXml = SonosXmlParser.extractTagValue(xml, "Result")
            if (resultXml.isNullOrBlank()) {
                Log.d(TAG, "Queue browse returned empty Result")
                return emptyList()
            }

            SonosXmlParser.parseQueueDidl(resultXml, startIndex).also {
                Log.d(TAG, "Parsed ${it.size} queue item(s)")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse queue browse response", e)
            null
        }
    }

    // ──────────────────────────────────────────────
    // ContentDirectory — Sonos Favorites (FV:2)
    // ──────────────────────────────────────────────

    /**
     * Browses the user's Sonos Favorites (ContentDirectory object `FV:2`).
     * Returns up to [count] favorites parsed from the DIDL-Lite response, or
     * null on failure.
     */
    suspend fun browseFavorites(
        ip: String,
        port: Int = 1400,
        count: Int = 50
    ): List<FavoriteInfo>? {
        val xml = soapClient.invoke(
            ip, port,
            SonosSoapClient.Service.CONTENT_DIRECTORY,
            "Browse",
            listOf(
                "ObjectID" to "FV:2",
                "BrowseFlag" to "BrowseDirectChildren",
                "Filter" to "*",
                "StartingIndex" to "0",
                "RequestedCount" to count.toString(),
                "SortCriteria" to ""
            )
        ) ?: return null

        return try {
            val resultXml = SonosXmlParser.extractTagValue(xml, "Result")
            if (resultXml.isNullOrBlank()) {
                Log.d(TAG, "Favorites browse returned empty Result")
                return emptyList()
            }
            SonosXmlParser.parseFavoritesDidl(resultXml).also {
                Log.d(TAG, "Parsed ${it.size} favorite(s)")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse favorites browse response", e)
            null
        }
    }

    /**
     * Starts playback of a favorite. Invoke on the group coordinator.
     *
     * Two playback paths depending on the favorite type:
     *  - **Containers** (playlists like Apple Music "Favorite Songs" or YT Music
     *    "Your Likes", albums, artist radio): their URI is an
     *    `x-rincon-cpcontainer:` reference or their DIDL class is
     *    `object.container.*`. These cannot be set as the transport URI directly
     *    (Sonos returns a SOAP fault → "command failed"). They must be cleared
     *    into the queue with AddURIToQueue, then played from the queue URI.
     *  - **Single items** (radio stations, streams, individual tracks): set the
     *    transport URI directly and play.
     *
     * @param coordinatorUuid UUID of the group coordinator (e.g. "RINCON_xxx"),
     *   needed to build the `x-rincon-queue:` URI for container playback.
     */
    suspend fun playFavorite(
        ip: String,
        port: Int = 1400,
        uri: String,
        metadata: String,
        coordinatorUuid: String?
    ): Boolean {
        val coordinator = coordinatorUuid?.takeIf { it.isNotBlank() }
        val isContainer = isContainerFavorite(uri, metadata)
        val canQueue = coordinator != null
        Log.d(
            TAG,
            "playFavorite: uri=${uri.substringBefore(':')}:… isContainer=$isContainer " +
                "canQueue=$canQueue coordinator=$coordinator metadataLen=${metadata.length}"
        )

        // Prefer the strategy that matches the detected type, but fall back to the
        // other if it is rejected — favorite content types are hard to detect
        // perfectly (cpcontainer vs. direct stream vs. service quirks), so we try
        // both rather than report failure on a single mis-detection.
        val preferQueue = isContainer && canQueue
        val primary = if (preferQueue) {
            playContainerFromQueue(ip, port, uri, metadata, coordinator)
        } else {
            playSingleUri(ip, port, uri, metadata)
        }
        when (primary) {
            CommandTransportOutcome.ACKNOWLEDGED -> return true
            // A lost response can follow a speaker that already acted. Falling back
            // would clear the queue it just started, so ask it instead.
            CommandTransportOutcome.UNKNOWN -> return confirmPlaying(ip, port)
            CommandTransportOutcome.REJECTED -> Unit
        }

        Log.w(TAG, "Favorite primary path (queue=$preferQueue) rejected — trying fallback")
        val fallback = when {
            preferQueue -> playSingleUri(ip, port, uri, metadata)
            coordinator != null -> playContainerFromQueue(ip, port, uri, metadata, coordinator)
            else -> return false
        }
        return when (fallback) {
            CommandTransportOutcome.ACKNOWLEDGED -> true
            CommandTransportOutcome.UNKNOWN -> confirmPlaying(ip, port)
            CommandTransportOutcome.REJECTED -> false
        }
    }

    /**
     * Settles a favorite whose last step lost its response. Starting a streamed
     * favorite from idle can outlast the reply, so give the speaker a few seconds
     * to report PLAYING before calling it a failure.
     */
    private suspend fun confirmPlaying(ip: String, port: Int): Boolean {
        repeat(FAVORITE_CONFIRM_ATTEMPTS) { attempt ->
            if (attempt > 0) delay(FAVORITE_CONFIRM_INTERVAL_MS)
            val state = getTransportInfo(ip, port)?.state
            Log.d(TAG, "playFavorite: confirming — transport=$state")
            if (state == "PLAYING" || state == "TRANSITIONING") return true
        }
        return false
    }

    /** True if the favorite references a container (playlist/album/station list). */
    private fun isContainerFavorite(uri: String, metadata: String): Boolean =
        uri.startsWith("x-rincon-cpcontainer:") ||
            metadata.contains("object.container", ignoreCase = true)

    /**
     * Sets the transport URI to a single item and presses play.
     *
     * Both steps use the slow profile: from idle, the speaker resolves the
     * stream with the music service before it answers, which routinely outlasts
     * the 1.5s fail-fast budget and surfaced as a false "command failed".
     */
    private suspend fun playSingleUri(
        ip: String,
        port: Int,
        uri: String,
        metadata: String
    ): CommandTransportOutcome {
        val set = invokeSimpleOutcome(
            ip, port,
            SonosSoapClient.Service.AV_TRANSPORT, "SetAVTransportURI",
            listOf(
                "InstanceID" to INSTANCE_ID,
                "CurrentURI" to uri,
                "CurrentURIMetaData" to metadata
            ),
            priority = SonosSoapClient.Priority.SLOW_COMMAND
        )
        if (set == CommandTransportOutcome.REJECTED) return set
        return invokeSimpleOutcome(
            ip, port,
            SonosSoapClient.Service.AV_TRANSPORT, "Play",
            listOf("InstanceID" to INSTANCE_ID, "Speed" to "1"),
            priority = SonosSoapClient.Priority.SLOW_COMMAND
        )
    }

    /**
     * Replaces the queue with a container favorite and plays it. Clears the
     * existing queue, enqueues the container, points the transport at the queue,
     * then plays.
     */
    private suspend fun playContainerFromQueue(
        ip: String,
        port: Int,
        uri: String,
        metadata: String,
        coordinatorUuid: String
    ): CommandTransportOutcome {
        // Clearing the queue is best-effort; an empty queue still returns success.
        // Use the slow profile — clearing a multi-thousand-track queue isn't instant.
        invokeSimple(
            ip, port,
            SonosSoapClient.Service.AV_TRANSPORT, "RemoveAllTracksFromQueue",
            listOf("InstanceID" to INSTANCE_ID),
            priority = SonosSoapClient.Priority.SLOW_COMMAND
        )

        // Enqueuing a large playlist makes the speaker pull every track from the
        // music service — thousands of tracks can take 10-30s. Needs the long
        // read timeout, or it false-fails with "command failed". A lost response
        // still carries on: the speaker may well have filled the queue.
        val added = invokeSimpleOutcome(
            ip, port,
            SonosSoapClient.Service.AV_TRANSPORT, "AddURIToQueue",
            listOf(
                "InstanceID" to INSTANCE_ID,
                "EnqueuedURI" to uri,
                "EnqueuedURIMetaData" to metadata,
                "DesiredFirstTrackNumberEnqueued" to "0",
                "EnqueueAsNext" to "0"
            ),
            priority = SonosSoapClient.Priority.SLOW_COMMAND
        )
        if (added == CommandTransportOutcome.REJECTED) {
            Log.w(TAG, "AddURIToQueue rejected for container favorite")
            return added
        }

        // Switching a soundbar off its TV input, or waking an idle speaker, can
        // take longer than the fail-fast budget — these get the slow profile too.
        val pointed = invokeSimpleOutcome(
            ip, port,
            SonosSoapClient.Service.AV_TRANSPORT, "SetAVTransportURI",
            listOf(
                "InstanceID" to INSTANCE_ID,
                "CurrentURI" to "x-rincon-queue:$coordinatorUuid#0",
                "CurrentURIMetaData" to ""
            ),
            priority = SonosSoapClient.Priority.SLOW_COMMAND
        )
        if (pointed == CommandTransportOutcome.REJECTED) return pointed

        val played = invokeSimpleOutcome(
            ip, port,
            SonosSoapClient.Service.AV_TRANSPORT, "Play",
            listOf("InstanceID" to INSTANCE_ID, "Speed" to "1"),
            priority = SonosSoapClient.Priority.SLOW_COMMAND
        )
        // A step whose reply was lost leaves the whole attempt unconfirmed.
        return if (played == CommandTransportOutcome.ACKNOWLEDGED &&
            (added == CommandTransportOutcome.UNKNOWN || pointed == CommandTransportOutcome.UNKNOWN)
        ) CommandTransportOutcome.UNKNOWN else played
    }

    // ──────────────────────────────────────────────
    // ZoneGroupTopology — Zone & Group management
    // ──────────────────────────────────────────────

    /**
     * Gets the current zone group topology — all speakers and their groupings.
     *
     * Returns null if the request fails.
     */
    suspend fun getZoneGroupState(ip: String, port: Int = 1400): List<ZoneGroup>? {
        val xml = soapClient.invoke(
            ip, port,
            SonosSoapClient.Service.ZONE_GROUP_TOPOLOGY,
            "GetZoneGroupState",
            emptyList()
        ) ?: return null

        return try {
            val stateXml = SonosXmlParser.extractTagValue(xml, "ZoneGroupState")
            if (stateXml.isNullOrBlank()) {
                Log.w(TAG, "GetZoneGroupState returned empty ZoneGroupState")
                return emptyList()
            }

            SonosXmlParser.parseZoneGroupState(stateXml).also { groups ->
                Log.d(TAG, "Parsed ${groups.size} zone group(s) with ${groups.sumOf { it.members.size }} total member(s)")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse GetZoneGroupState", e)
            null
        }
    }

    // ──────────────────────────────────────────────
    // Internal helpers
    // ──────────────────────────────────────────────

    /**
     * Invokes a SOAP action that has no meaningful response body (commands like Play, Pause, etc.).
     * Returns true if the request succeeded (non-null response), false otherwise.
     *
     * These are all user-initiated commands, so they use the fail-fast
     * [SonosSoapClient.Priority.CONTROL] profile — a tap that won't land should
     * surface "tap to retry" quickly rather than hang on the patient poll timeout.
     */
    private suspend fun invokeSimple(
        ip: String,
        port: Int,
        service: SonosSoapClient.Service,
        action: String,
        params: List<Pair<String, String>>,
        priority: SonosSoapClient.Priority = SonosSoapClient.Priority.CONTROL
    ): Boolean = invokeSimpleOutcome(ip, port, service, action, params, priority).isAcknowledged

    private suspend fun invokeSimpleOutcome(
        ip: String,
        port: Int,
        service: SonosSoapClient.Service,
        action: String,
        params: List<Pair<String, String>>,
        priority: SonosSoapClient.Priority = SonosSoapClient.Priority.CONTROL
    ): CommandTransportOutcome {
        val outcome = commandOutcomeFor(
            soapClient.invokeResult(ip, port, service, action, params, priority)
        )
        if (outcome == CommandTransportOutcome.UNKNOWN) {
            Log.w(TAG, "$action outcome is unknown for $ip:$port")
        }
        return outcome
    }
}
