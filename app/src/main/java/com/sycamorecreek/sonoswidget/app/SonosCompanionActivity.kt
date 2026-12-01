package com.sycamorecreek.sonoswidget.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import com.sycamorecreek.sonoswidget.data.SonosRepository
import com.sycamorecreek.sonoswidget.service.PlaybackService

/**
 * Thin Compose Activity host for the Sonos Widget companion app.
 *
 * State and async work live in [CompanionViewModel] (surviving configuration
 * changes), while composables live in [CompanionScreens].
 */
class SonosCompanionActivity : ComponentActivity() {

    companion object {
        private const val TAG = "SonosCompanionActivity"
        const val EXTRA_SONOS_APP_UNAVAILABLE = "sonos_app_unavailable"
        const val EXTRA_ROOM_CHOOSER = "room_chooser"
    }

    private val viewModel: CompanionViewModel by viewModels()

    private val nearbyWifiPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            Log.d(TAG, "NEARBY_WIFI_DEVICES granted — reloading settings")
            viewModel.loadSettings()
        } else {
            Log.w(TAG, "NEARBY_WIFI_DEVICES denied — local discovery will be unavailable")
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.refreshPrerequisites()
        if (!granted && !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
            openNotificationSettings()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        handleIntent(intent)
        if (!viewModel.uiState.value.showSonosUnavailableExplanation) {
            requestNearbyWifiPermissionIfNeeded()
        }

        setContent {
            val darkTheme = isSystemInDarkTheme()
            val colorScheme = if (darkTheme) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)

            MaterialTheme(colorScheme = colorScheme) {
                val widgetState by viewModel.widgetState.collectAsState()
                val uiState by viewModel.uiState.collectAsState()

                Scaffold { padding ->
                    Surface(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(padding)
                    ) {
                        CompanionScreen(
                            state = widgetState,
                            uiState = uiState,
                            onSignIn = ::startOAuthLogin,
                            onSignOut = viewModel::signOut,
                            onScan = viewModel::scanForSpeakers,
                            onEnableNotifications = ::requestNotificationPermission,
                            onOpenSonos = { SonosAppLauncher.launchSonosApp(this) },
                            onGetSonos = { SonosAppLauncher.openSonosStore(this) },
                            onAddIp = viewModel::addManualIp,
                            onRemoveIp = viewModel::removeManualIp,
                            onTestIp = viewModel::testManualIp,
                            onRoomFollowModeChange = viewModel::updateRoomFollowMode,
                            onSelectDefaultZone = viewModel::selectDefaultZone,
                            onClearDefaultZone = viewModel::clearDefaultZone,
                            onSelectQuickPlay = viewModel::selectQuickPlay,
                            onClearCache = viewModel::clearImageCache,
                            onRefreshWidget = viewModel::refreshWidget,
                            onSwitchRoom = viewModel::switchRoom,
                            onDismissSonosUnavailableExplanation = {
                                viewModel.dismissSonosUnavailableExplanation()
                                finish()
                            }
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        PlaybackService.start(this)
        viewModel.refreshPrerequisites()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
        if (!viewModel.uiState.value.showSonosUnavailableExplanation) {
            requestNearbyWifiPermissionIfNeeded()
        }
    }

    private fun handleIntent(intent: Intent?) {
        viewModel.setIntentFlags(
            showRoomChooser = intent?.getBooleanExtra(EXTRA_ROOM_CHOOSER, false) == true,
            showSonosUnavailableExplanation = intent?.getBooleanExtra(EXTRA_SONOS_APP_UNAVAILABLE, false) == true
        )
        val data = intent?.data ?: return
        val isHttpsCallback = data.scheme == "https" &&
            data.host == "sycamorecreekconsulting.com" &&
            data.path == "/callback"
        if (!isHttpsCallback) return

        val code = data.getQueryParameter("code")
        val state = data.getQueryParameter("state")
        val error = data.getQueryParameter("error")

        when {
            error != null -> {
                Log.e(TAG, "OAuth error: $error")
                viewModel.reportOAuthError("Authorization denied: $error")
            }
            code == null -> {
                Log.e(TAG, "No authorization code in callback")
                viewModel.reportOAuthError("No authorization code received")
            }
            !viewModel.verifyAndConsumeOAuthState(state) -> {
                Log.e(TAG, "OAuth state verification failed")
                viewModel.reportOAuthError("Security check failed (state mismatch)")
            }
            else -> viewModel.exchangeOAuthCode(code)
        }
    }

    private fun startOAuthLogin() {
        viewModel.markOAuthLaunching()
        SonosRepository.getInstance(applicationContext).oAuthManager.launchLogin(this)
    }

    private fun requestNearbyWifiPermissionIfNeeded() {
        val status = ContextCompat.checkSelfPermission(this, Manifest.permission.NEARBY_WIFI_DEVICES)
        if (status != PackageManager.PERMISSION_GRANTED) {
            Log.d(TAG, "Requesting NEARBY_WIFI_DEVICES permission")
            nearbyWifiPermissionLauncher.launch(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
    }

    private fun requestNotificationPermission() {
        val status = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
        if (status == PackageManager.PERMISSION_GRANTED) {
            viewModel.refreshPrerequisites()
            return
        }
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun openNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        }
        runCatching { startActivity(intent) }
    }
}
