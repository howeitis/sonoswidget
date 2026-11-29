package com.sycamorecreek.sonoswidget.data

import android.content.Context
import android.os.SystemClock
import com.sycamorecreek.sonoswidget.service.AlbumArtLoader
import com.sycamorecreek.sonoswidget.service.NetworkUtils
import com.sycamorecreek.sonoswidget.service.ThemeExtractor
import com.sycamorecreek.sonoswidget.service.WidgetBackgroundRenderer
import com.sycamorecreek.sonoswidget.service.WifiReconnectWorker
import com.sycamorecreek.sonoswidget.sonos.cloud.CloudSonosController
import com.sycamorecreek.sonoswidget.sonos.local.CommandTransportOutcome
import com.sycamorecreek.sonoswidget.sonos.local.DiscoveredSpeaker
import com.sycamorecreek.sonoswidget.sonos.local.FavoriteInfo
import com.sycamorecreek.sonoswidget.sonos.local.LocalSonosController
import com.sycamorecreek.sonoswidget.sonos.local.MediaInfo
import com.sycamorecreek.sonoswidget.sonos.local.MuteInfo
import com.sycamorecreek.sonoswidget.sonos.local.PositionInfo
import com.sycamorecreek.sonoswidget.sonos.local.QueueItemInfo
import com.sycamorecreek.sonoswidget.sonos.local.TransportInfo
import com.sycamorecreek.sonoswidget.sonos.local.TransportSettings
import com.sycamorecreek.sonoswidget.sonos.local.VolumeInfo
import com.sycamorecreek.sonoswidget.sonos.local.ZoneGroup
import com.sycamorecreek.sonoswidget.widget.RepeatMode
import com.sycamorecreek.sonoswidget.widget.SonosWidgetState
import com.sycamorecreek.sonoswidget.widget.WidgetColorPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext

/**
 * Context-free local UPnP/SOAP transport contract so discovery, polling,
 * grouping, and command routing can be unit-tested on the JVM.
 */
internal interface LocalSonosTransport {
    fun hasLocalNetworkPermission(): Boolean
    suspend fun discoverSpeakers(): List<DiscoveredSpeaker>
    suspend fun playOutcome(ip: String, port: Int = 1400): CommandTransportOutcome
    suspend fun pauseOutcome(ip: String, port: Int = 1400): CommandTransportOutcome
    suspend fun nextOutcome(ip: String, port: Int = 1400): CommandTransportOutcome
    suspend fun previousOutcome(ip: String, port: Int = 1400): CommandTransportOutcome
    suspend fun seekOutcome(ip: String, port: Int = 1400, positionMs: Long): CommandTransportOutcome
    suspend fun setPlayMode(ip: String, port: Int = 1400, playMode: String): Boolean
    suspend fun getTransportSettings(ip: String, port: Int = 1400): TransportSettings?
    suspend fun getTransportInfo(ip: String, port: Int = 1400): TransportInfo?
    suspend fun getMediaInfo(ip: String, port: Int = 1400): MediaInfo?
    suspend fun setVolumeOutcome(ip: String, port: Int = 1400, volume: Int): CommandTransportOutcome
    suspend fun getMute(ip: String, port: Int = 1400): MuteInfo?
    suspend fun setMuteOutcome(ip: String, port: Int = 1400, muted: Boolean): CommandTransportOutcome
    suspend fun getGroupVolume(ip: String, port: Int = 1400): VolumeInfo?
    suspend fun setGroupVolumeOutcome(ip: String, port: Int = 1400, volume: Int): CommandTransportOutcome
    suspend fun getGroupMute(ip: String, port: Int = 1400): MuteInfo?
    suspend fun setGroupMuteOutcome(ip: String, port: Int = 1400, muted: Boolean): CommandTransportOutcome
    suspend fun getZoneGroupState(ip: String, port: Int = 1400): List<ZoneGroup>?
    suspend fun seekToTrack(ip: String, port: Int = 1400, trackNr: Int): Boolean
    suspend fun browseQueue(ip: String, port: Int = 1400, startIndex: Int = 0, count: Int = 20): List<QueueItemInfo>?
    suspend fun browseFavorites(ip: String, port: Int = 1400, count: Int = 50): List<FavoriteInfo>?
    suspend fun playFavorite(ip: String, port: Int = 1400, uri: String, metadata: String, coordinatorUuid: String?): Boolean
    suspend fun addToGroup(ip: String, port: Int = 1400, coordinatorUuid: String): Boolean
    suspend fun removeFromGroup(ip: String, port: Int = 1400): Boolean
    suspend fun pollPlaybackState(ip: String, port: Int = 1400): Triple<TransportInfo?, PositionInfo?, VolumeInfo?>
}

/** Production adapter binding [LocalSonosController] with an application [Context]. */
internal class AndroidLocalSonosTransport(
    context: Context,
    private val controller: LocalSonosController
) : LocalSonosTransport {
    private val appContext = context.applicationContext

    override fun hasLocalNetworkPermission(): Boolean = controller.hasLocalNetworkPermission(appContext)
    override suspend fun discoverSpeakers(): List<DiscoveredSpeaker> = controller.discoverSpeakers(appContext)
    override suspend fun playOutcome(ip: String, port: Int): CommandTransportOutcome = controller.playOutcome(ip, port)
    override suspend fun pauseOutcome(ip: String, port: Int): CommandTransportOutcome = controller.pauseOutcome(ip, port)
    override suspend fun nextOutcome(ip: String, port: Int): CommandTransportOutcome = controller.nextOutcome(ip, port)
    override suspend fun previousOutcome(ip: String, port: Int): CommandTransportOutcome = controller.previousOutcome(ip, port)
    override suspend fun seekOutcome(ip: String, port: Int, positionMs: Long): CommandTransportOutcome =
        controller.seekOutcome(ip, port, positionMs)
    override suspend fun setPlayMode(ip: String, port: Int, playMode: String): Boolean =
        controller.setPlayMode(ip, port, playMode)
    override suspend fun getTransportSettings(ip: String, port: Int): TransportSettings? =
        controller.getTransportSettings(ip, port)
    override suspend fun getTransportInfo(ip: String, port: Int): TransportInfo? =
        controller.getTransportInfo(ip, port)
    override suspend fun getMediaInfo(ip: String, port: Int): MediaInfo? =
        controller.getMediaInfo(ip, port)
    override suspend fun setVolumeOutcome(ip: String, port: Int, volume: Int): CommandTransportOutcome =
        controller.setVolumeOutcome(ip, port, volume)
    override suspend fun getMute(ip: String, port: Int): MuteInfo? = controller.getMute(ip, port)
    override suspend fun setMuteOutcome(ip: String, port: Int, muted: Boolean): CommandTransportOutcome =
        controller.setMuteOutcome(ip, port, muted)
    override suspend fun getGroupVolume(ip: String, port: Int): VolumeInfo? = controller.getGroupVolume(ip, port)
    override suspend fun setGroupVolumeOutcome(ip: String, port: Int, volume: Int): CommandTransportOutcome =
        controller.setGroupVolumeOutcome(ip, port, volume)
    override suspend fun getGroupMute(ip: String, port: Int): MuteInfo? = controller.getGroupMute(ip, port)
    override suspend fun setGroupMuteOutcome(ip: String, port: Int, muted: Boolean): CommandTransportOutcome =
        controller.setGroupMuteOutcome(ip, port, muted)
    override suspend fun getZoneGroupState(ip: String, port: Int): List<ZoneGroup>? =
        controller.getZoneGroupState(ip, port)
    override suspend fun seekToTrack(ip: String, port: Int, trackNr: Int): Boolean =
        controller.seekToTrack(ip, port, trackNr)
    override suspend fun browseQueue(ip: String, port: Int, startIndex: Int, count: Int): List<QueueItemInfo>? =
        controller.browseQueue(ip, port, startIndex, count)
    override suspend fun browseFavorites(ip: String, port: Int, count: Int): List<FavoriteInfo>? =
        controller.browseFavorites(ip, port, count)
    override suspend fun playFavorite(
        ip: String,
        port: Int,
        uri: String,
        metadata: String,
        coordinatorUuid: String?
    ): Boolean = controller.playFavorite(ip, port, uri, metadata, coordinatorUuid)
    override suspend fun addToGroup(ip: String, port: Int, coordinatorUuid: String): Boolean =
        controller.addToGroup(ip, port, coordinatorUuid)
    override suspend fun removeFromGroup(ip: String, port: Int): Boolean = controller.removeFromGroup(ip, port)
    override suspend fun pollPlaybackState(ip: String, port: Int): Triple<TransportInfo?, PositionInfo?, VolumeInfo?> =
        controller.pollPlaybackState(ip, port)
}

/** Sonos Cloud controller seam so discovery and cloud polling are JVM-testable. */
internal interface CloudSonosTransport {
    val isLoggedIn: Boolean
    val isRateLimited: Boolean
    suspend fun getPlaybackStatus(): SonosWidgetState?
    suspend fun play(): Boolean
    suspend fun pause(): Boolean
    suspend fun next(): Boolean
    suspend fun previous(): Boolean
    suspend fun setVolume(volume: Int): Boolean
    suspend fun setShuffle(enabled: Boolean): Boolean
    suspend fun setRepeat(repeatMode: RepeatMode): Boolean
    fun setActiveGroup(zoneOrGroupId: String)
    fun clearCache()
}

/** Production adapter delegating [CloudSonosTransport] to [CloudSonosController]. */
internal class AndroidCloudSonosTransport(
    private val controller: CloudSonosController
) : CloudSonosTransport {
    override val isLoggedIn: Boolean get() = controller.isLoggedIn
    override val isRateLimited: Boolean get() = controller.isRateLimited
    override suspend fun getPlaybackStatus(): SonosWidgetState? = controller.getPlaybackStatus()
    override suspend fun play(): Boolean = controller.play()
    override suspend fun pause(): Boolean = controller.pause()
    override suspend fun next(): Boolean = controller.next()
    override suspend fun previous(): Boolean = controller.previous()
    override suspend fun setVolume(volume: Int): Boolean = controller.setVolume(volume)
    override suspend fun setShuffle(enabled: Boolean): Boolean = controller.setShuffle(enabled)
    override suspend fun setRepeat(repeatMode: RepeatMode): Boolean = controller.setRepeat(repeatMode)
    override fun setActiveGroup(zoneOrGroupId: String) = controller.setActiveGroup(zoneOrGroupId)
    override fun clearCache() = controller.clearCache()
}

/** Preferences seam implemented by [AndroidSonosPreferencesStore] and fake test stores. */
internal interface SonosPreferencesStore {
    val activeSpeaker: Flow<SonosPreferences.ActiveSpeaker?>
    suspend fun saveActiveSpeaker(zoneId: String, zoneName: String, ip: String, port: Int)
    suspend fun getManualIps(): Set<String>
    suspend fun migrateExperiencePreferences(hasPersistedWidgetState: Boolean = false): SonosPreferences.RoomFollowPreferences
    suspend fun getRoomFollowPreferences(): SonosPreferences.RoomFollowPreferences
    suspend fun getQuickPlayPicks(): List<QuickPlayPolicy.Pick?>
}

/** Production adapter delegating [SonosPreferencesStore] to [SonosPreferences]. */
internal class AndroidSonosPreferencesStore(
    private val preferences: SonosPreferences
) : SonosPreferencesStore {
    override val activeSpeaker: Flow<SonosPreferences.ActiveSpeaker?> get() = preferences.activeSpeaker
    override suspend fun saveActiveSpeaker(zoneId: String, zoneName: String, ip: String, port: Int) =
        preferences.saveActiveSpeaker(zoneId, zoneName, ip, port)
    override suspend fun getManualIps(): Set<String> = preferences.getManualIps()
    override suspend fun migrateExperiencePreferences(hasPersistedWidgetState: Boolean) =
        preferences.migrateExperiencePreferences(hasPersistedWidgetState)
    override suspend fun getRoomFollowPreferences() = preferences.getRoomFollowPreferences()
    override suspend fun getQuickPlayPicks() = preferences.getQuickPlayPicks()
}

/** Android-free artwork/palette/background pipeline seam for [ArtworkPipeline]. */
internal interface ArtworkStore {
    suspend fun loadExtractAndRender(
        artUrl: String?,
        speakerIp: String?,
        artworkVersion: String,
        cachedPalette: WidgetColorPalette?,
        reuseCachedPalette: Boolean
    ): WidgetColorPalette?

    fun clearBackground()
}

/** Production [ArtworkStore] delegating to Coil, Palette, and [WidgetBackgroundRenderer]. */
internal class AndroidArtworkStore(context: Context) : ArtworkStore {
    private val appContext = context.applicationContext

    override suspend fun loadExtractAndRender(
        artUrl: String?,
        speakerIp: String?,
        artworkVersion: String,
        cachedPalette: WidgetColorPalette?,
        reuseCachedPalette: Boolean
    ): WidgetColorPalette? {
        val artBitmap = AlbumArtLoader.loadAndCache(
            context = appContext,
            artUrl = artUrl,
            speakerIp = speakerIp,
            artworkVersion = artworkVersion
        ) ?: return null

        val palette = if (reuseCachedPalette && cachedPalette != null) {
            cachedPalette
        } else {
            withContext(Dispatchers.Default) {
                ThemeExtractor.extractFromBitmap(artBitmap)
            }
        }
        WidgetBackgroundRenderer.renderAndCache(appContext, artBitmap, artUrl)
        return palette
    }

    override fun clearBackground() {
        WidgetBackgroundRenderer.clear(appContext)
    }
}

/** Lightweight speaker liveness probe seam (HTTP HEAD `/xml/device_description.xml`). */
internal fun interface SpeakerReachabilityProbe {
    suspend fun isReachable(ip: String, port: Int): Boolean
}

/** Clock and OS environment seam for repository coordinators. */
internal interface RepositoryEnvironment {
    fun isOnWifi(): Boolean
    fun scheduleWifiReconnect()
    fun nowMs(): Long
    fun elapsedRealtimeMs(): Long
}

internal class AndroidRepositoryEnvironment(context: Context) : RepositoryEnvironment {
    private val appContext = context.applicationContext

    override fun isOnWifi(): Boolean = NetworkUtils.isOnWifi(appContext)
    override fun scheduleWifiReconnect() {
        WifiReconnectWorker.scheduleOnWifiAvailable(appContext)
    }
    override fun nowMs(): Long = System.currentTimeMillis()
    override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
}
