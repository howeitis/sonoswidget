package com.sycamorecreek.sonoswidget.app

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.sycamorecreek.sonoswidget.data.QuickPlayPolicy
import com.sycamorecreek.sonoswidget.data.SonosPreferences
import com.sycamorecreek.sonoswidget.data.SonosRepository
import com.sycamorecreek.sonoswidget.service.AlbumArtLoader
import com.sycamorecreek.sonoswidget.service.NetworkUtils
import com.sycamorecreek.sonoswidget.service.PlaybackService
import com.sycamorecreek.sonoswidget.widget.Favorite
import com.sycamorecreek.sonoswidget.widget.SonosWidgetState
import com.sycamorecreek.sonoswidget.widget.Zone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal enum class AccountUiState { IDLE, LOADING, SUCCESS, ERROR }

internal data class CompanionUiState(
    val accountState: AccountUiState = AccountUiState.IDLE,
    val accountMessage: String = "",
    val isLoggedIn: Boolean = false,
    val manualIps: List<String> = emptyList(),
    val ipTestResults: Map<String, Boolean?> = emptyMap(),
    val defaultZoneId: String? = null,
    val defaultZoneName: String? = null,
    val roomFollowMode: SonosPreferences.RoomFollowMode = SonosPreferences.RoomFollowMode.STAY_WITH_ROOM,
    val quickPlayPicks: List<QuickPlayPolicy.Pick?> = List(QuickPlayPolicy.SLOT_COUNT) { null },
    val cacheSizeBytes: Long = 0L,
    val connectedSpeakerIp: String? = null,
    val isOnWifi: Boolean = false,
    val hasNearbyPermission: Boolean = false,
    val hasNotificationPermission: Boolean = false,
    val isScanning: Boolean = false,
    val scanMessage: String? = null,
    val showRoomChooser: Boolean = false,
    val showSonosUnavailableExplanation: Boolean = false,
    val sonosInstalled: Boolean = false
)

/**
 * Survives configuration changes (rotation, foldable posture) and owns all
 * asynchronous operations for [SonosCompanionActivity] on [viewModelScope].
 */
class CompanionViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val TAG = "CompanionViewModel"
    }

    private val appContext = application.applicationContext
    private val repository = SonosRepository.getInstance(appContext)
    private val oAuthManager = repository.oAuthManager
    private val preferences = repository.sonosPreferences

    val widgetState: StateFlow<SonosWidgetState> = repository.widgetState

    private val _uiState = MutableStateFlow(
        CompanionUiState(
            isLoggedIn = repository.isCloudAvailable,
            sonosInstalled = SonosAppLauncher.isSonosInstalled(appContext)
        )
    )
    internal val uiState: StateFlow<CompanionUiState> = _uiState.asStateFlow()

    init {
        loadSettings()
    }

    fun setIntentFlags(showRoomChooser: Boolean, showSonosUnavailableExplanation: Boolean) {
        _uiState.update {
            it.copy(
                showRoomChooser = showRoomChooser,
                showSonosUnavailableExplanation = showSonosUnavailableExplanation
            )
        }
    }

    fun dismissSonosUnavailableExplanation() {
        _uiState.update { it.copy(showSonosUnavailableExplanation = false) }
    }

    fun markOAuthLaunching() {
        _uiState.update {
            it.copy(accountState = AccountUiState.LOADING, accountMessage = "Opening Sonos login…")
        }
    }

    fun reportOAuthError(message: String) {
        _uiState.update {
            it.copy(accountState = AccountUiState.ERROR, accountMessage = message)
        }
    }

    fun verifyAndConsumeOAuthState(received: String?): Boolean =
        oAuthManager.verifyAndConsumeState(received)

    fun exchangeOAuthCode(code: String) {
        _uiState.update {
            it.copy(accountState = AccountUiState.LOADING, accountMessage = "Signing in…")
        }
        viewModelScope.launch {
            val success = oAuthManager.handleCallback(code)
            if (success) {
                _uiState.update {
                    it.copy(
                        isLoggedIn = true,
                        accountState = AccountUiState.SUCCESS,
                        accountMessage = "Signed in to Sonos"
                    )
                }
                Log.d(TAG, "OAuth completed — triggering discovery")
                PlaybackService.pollNow(appContext)
            } else {
                _uiState.update {
                    it.copy(
                        accountState = AccountUiState.ERROR,
                        accountMessage = "Failed to complete sign in. Please try again."
                    )
                }
                Log.e(TAG, "Token exchange failed")
            }
        }
    }

    fun signOut() {
        _uiState.update {
            it.copy(
                isLoggedIn = false,
                accountState = AccountUiState.IDLE,
                accountMessage = ""
            )
        }
        viewModelScope.launch {
            repository.signOutCloud()
        }
        Log.d(TAG, "User signed out")
    }

    fun loadSettings() {
        viewModelScope.launch {
            val ips = withContext(Dispatchers.IO) { preferences.getManualIps().toList() }
            val roomPrefs = withContext(Dispatchers.IO) { preferences.getRoomFollowPreferences() }
            val picks = withContext(Dispatchers.IO) { preferences.getQuickPlayPicks() }
            val cacheSize = withContext(Dispatchers.IO) { AlbumArtLoader.getDiskCacheSize(appContext) }
            val activeIp = withContext(Dispatchers.IO) { preferences.activeSpeaker.first()?.ip }

            _uiState.update {
                it.copy(
                    isLoggedIn = repository.isCloudAvailable,
                    manualIps = ips,
                    defaultZoneId = roomPrefs.target?.id,
                    defaultZoneName = roomPrefs.target?.name,
                    roomFollowMode = roomPrefs.mode,
                    quickPlayPicks = picks,
                    cacheSizeBytes = cacheSize,
                    connectedSpeakerIp = activeIp,
                    isOnWifi = NetworkUtils.isOnWifi(appContext),
                    hasNearbyPermission = repository.hasLocalNetworkPermission(),
                    hasNotificationPermission = hasNotificationPermission(),
                    sonosInstalled = SonosAppLauncher.isSonosInstalled(appContext)
                )
            }
        }
    }

    fun refreshPrerequisites() {
        val onWifi = NetworkUtils.isOnWifi(appContext)
        val hasPerm = repository.hasLocalNetworkPermission()
        val hasNotifPerm = hasNotificationPermission()
        val sonosInstalled = SonosAppLauncher.isSonosInstalled(appContext)
        _uiState.update {
            it.copy(
                isOnWifi = onWifi,
                hasNearbyPermission = hasPerm,
                hasNotificationPermission = hasNotifPerm,
                sonosInstalled = sonosInstalled
            )
        }
        viewModelScope.launch {
            val ip = withContext(Dispatchers.IO) { preferences.activeSpeaker.first()?.ip }
            _uiState.update { it.copy(connectedSpeakerIp = ip) }
        }
    }

    private fun hasNotificationPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED

    fun scanForSpeakers() {
        if (_uiState.value.isScanning) return
        _uiState.update { it.copy(isScanning = true, scanMessage = null) }
        viewModelScope.launch {
            try {
                val found = withContext(Dispatchers.IO) { repository.discoverAndConnect() }
                val message = if (found) {
                    withContext(Dispatchers.IO) { repository.pollAndUpdate() }
                    val zoneCount = repository.widgetState.value.zones.size
                    PlaybackService.pollNow(appContext)
                    if (zoneCount > 0) "Found $zoneCount speaker(s)" else "Connected"
                } else {
                    "No speakers found"
                }
                _uiState.update { it.copy(scanMessage = message) }
                refreshPrerequisites()
            } catch (e: Exception) {
                Log.e(TAG, "Scan failed", e)
                _uiState.update { it.copy(scanMessage = "Scan failed: ${e.message}") }
            } finally {
                _uiState.update { it.copy(isScanning = false) }
            }
        }
    }

    fun addManualIp(ip: String) {
        val trimmed = ip.trim()
        if (trimmed.isBlank() || trimmed in _uiState.value.manualIps || !isValidIpAddress(trimmed)) return
        _uiState.update { it.copy(manualIps = it.manualIps + trimmed) }
        viewModelScope.launch(Dispatchers.IO) { preferences.addManualIp(trimmed) }
        testManualIp(trimmed)
    }

    fun removeManualIp(ip: String) {
        _uiState.update {
            it.copy(
                manualIps = it.manualIps - ip,
                ipTestResults = it.ipTestResults - ip
            )
        }
        viewModelScope.launch(Dispatchers.IO) { preferences.removeManualIp(ip) }
    }

    fun testManualIp(ip: String) {
        _uiState.update { it.copy(ipTestResults = it.ipTestResults + (ip to null)) }
        viewModelScope.launch {
            val reachable = repository.probeSpeakerReachable(ip, 1400)
            _uiState.update { it.copy(ipTestResults = it.ipTestResults + (ip to reachable)) }
            if (reachable) {
                Log.d(TAG, "Manual IP $ip reachable — triggering discovery")
                PlaybackService.pollNow(appContext)
            }
        }
    }

    fun selectDefaultZone(zone: Zone) {
        _uiState.update {
            it.copy(
                defaultZoneId = zone.id,
                defaultZoneName = zone.displayName,
                roomFollowMode = SonosPreferences.RoomFollowMode.STAY_WITH_ROOM
            )
        }
        viewModelScope.launch(Dispatchers.IO) {
            preferences.saveDefaultZone(zone.id, zone.displayName)
        }
    }

    fun clearDefaultZone() {
        _uiState.update {
            it.copy(
                defaultZoneId = null,
                defaultZoneName = null,
                roomFollowMode = SonosPreferences.RoomFollowMode.FOLLOW_PLAYING_MUSIC
            )
        }
        viewModelScope.launch(Dispatchers.IO) { preferences.clearDefaultZone() }
    }

    fun updateRoomFollowMode(mode: SonosPreferences.RoomFollowMode) {
        _uiState.update {
            it.copy(
                roomFollowMode = mode,
                defaultZoneId = if (mode == SonosPreferences.RoomFollowMode.FOLLOW_PLAYING_MUSIC) null else it.defaultZoneId,
                defaultZoneName = if (mode == SonosPreferences.RoomFollowMode.FOLLOW_PLAYING_MUSIC) null else it.defaultZoneName
            )
        }
        val state = _uiState.value
        viewModelScope.launch(Dispatchers.IO) {
            val target = if (mode == SonosPreferences.RoomFollowMode.STAY_WITH_ROOM) {
                state.defaultZoneId?.let { id ->
                    SonosPreferences.DefaultZone(id, state.defaultZoneName.orEmpty())
                }
            } else null
            preferences.saveRoomFollowPreferences(mode, target)
        }
    }

    fun switchRoom(zone: Zone) {
        viewModelScope.launch {
            repository.switchZone(zone.id)
            _uiState.update { it.copy(showRoomChooser = false) }
        }
    }

    fun selectQuickPlay(slot: Int, favorite: Favorite?) {
        val pick = favorite?.let { QuickPlayPolicy.Pick(it.id, it.title) }
        _uiState.update { current ->
            val updated = current.quickPlayPicks.toMutableList()
            if (slot in updated.indices) updated[slot] = pick
            current.copy(quickPlayPicks = updated)
        }
        viewModelScope.launch(Dispatchers.IO) {
            preferences.saveQuickPlayPick(slot, pick)
            repository.refreshQuickPlay()
        }
    }

    fun clearImageCache() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { AlbumArtLoader.clearAllDiskCache(appContext) }
            _uiState.update { it.copy(cacheSizeBytes = 0L) }
            Log.d(TAG, "Image cache cleared")
        }
    }

    fun refreshWidget() {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if (!repository.isConnected) repository.discoverAndConnect()
                    repository.pollAndUpdate()
                }
                val size = withContext(Dispatchers.IO) { AlbumArtLoader.getDiskCacheSize(appContext) }
                _uiState.update { it.copy(cacheSizeBytes = size) }
                Log.d(TAG, "Manual widget refresh triggered")
            } catch (e: Exception) {
                Log.e(TAG, "Widget refresh failed", e)
            }
        }
    }
}

internal fun isValidIpAddress(ip: String): Boolean {
    val parts = ip.split(".")
    if (parts.size != 4) return false
    return parts.all { part ->
        val num = part.toIntOrNull() ?: return false
        num in 0..255
    }
}
