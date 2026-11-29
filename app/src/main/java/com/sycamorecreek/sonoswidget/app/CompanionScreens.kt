package com.sycamorecreek.sonoswidget.app

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.sycamorecreek.sonoswidget.R
import com.sycamorecreek.sonoswidget.data.QuickPlayPolicy
import com.sycamorecreek.sonoswidget.data.SonosPreferences
import com.sycamorecreek.sonoswidget.service.AlbumArtLoader
import com.sycamorecreek.sonoswidget.widget.ConnectionMode
import com.sycamorecreek.sonoswidget.widget.Favorite
import com.sycamorecreek.sonoswidget.widget.PlaybackState
import com.sycamorecreek.sonoswidget.widget.SonosWidgetState
import com.sycamorecreek.sonoswidget.widget.Zone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun CompanionScreen(
    state: SonosWidgetState,
    uiState: CompanionUiState,
    onSignIn: () -> Unit,
    onSignOut: () -> Unit,
    onScan: () -> Unit,
    onEnableNotifications: () -> Unit,
    onOpenSonos: () -> Unit,
    onGetSonos: () -> Unit,
    onAddIp: (String) -> Unit,
    onRemoveIp: (String) -> Unit,
    onTestIp: (String) -> Unit,
    onRoomFollowModeChange: (SonosPreferences.RoomFollowMode) -> Unit,
    onSelectDefaultZone: (Zone) -> Unit,
    onClearDefaultZone: () -> Unit,
    onSelectQuickPlay: (Int, Favorite?) -> Unit,
    onClearCache: () -> Unit,
    onRefreshWidget: () -> Unit,
    onSwitchRoom: (Zone) -> Unit,
    onDismissSonosUnavailableExplanation: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 16.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Sonos Widget",
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Companion",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            ConnectionPill(state)
        }

        Spacer(modifier = Modifier.height(20.dp))

        NowPlayingCard(
            state = state,
            sonosInstalled = uiState.sonosInstalled,
            onOpenSonos = onOpenSonos,
            onGetSonos = onGetSonos
        )

        Spacer(modifier = Modifier.height(14.dp))

        if (uiState.showSonosUnavailableExplanation) {
            SonosUnavailableCard(
                onGetSonos = onGetSonos,
                onBack = onDismissSonosUnavailableExplanation
            )
            Spacer(modifier = Modifier.height(14.dp))
        }

        if (uiState.showRoomChooser) {
            RoomChooserCard(state = state, onSwitchRoom = onSwitchRoom)
            Spacer(modifier = Modifier.height(14.dp))
        }

        ConnectionCard(
            state = state,
            uiState = uiState,
            onScan = onScan,
            onEnableNotifications = onEnableNotifications
        )

        Spacer(modifier = Modifier.height(14.dp))

        SpeakersCard(
            state = state,
            uiState = uiState,
            onRoomFollowModeChange = onRoomFollowModeChange,
            onSelectDefaultZone = onSelectDefaultZone,
            onClearDefaultZone = onClearDefaultZone
        )

        Spacer(modifier = Modifier.height(14.dp))

        QuickPlayCard(
            favorites = state.favorites,
            quickPlayPicks = uiState.quickPlayPicks,
            onSelectQuickPlay = onSelectQuickPlay
        )

        Spacer(modifier = Modifier.height(14.dp))

        SonosAccountCard(
            uiState = uiState,
            onSignIn = onSignIn,
            onSignOut = onSignOut
        )

        Spacer(modifier = Modifier.height(14.dp))

        ManualIpsCard(
            manualIps = uiState.manualIps,
            ipTestResults = uiState.ipTestResults,
            onAddIp = onAddIp,
            onRemoveIp = onRemoveIp,
            onTestIp = onTestIp
        )

        Spacer(modifier = Modifier.height(14.dp))

        MaintenanceCard(
            cacheSizeBytes = uiState.cacheSizeBytes,
            onClearCache = onClearCache,
            onRefreshWidget = onRefreshWidget
        )

        Spacer(modifier = Modifier.height(28.dp))
    }
}

@Composable
private fun NowPlayingCard(
    state: SonosWidgetState,
    sonosInstalled: Boolean,
    onOpenSonos: () -> Unit,
    onGetSonos: () -> Unit
) {
    val context = LocalContext.current
    val hasTrack = state.currentTrack.name.isNotBlank()
    // Decode album art off the main thread and only when artworkVersion changes.
    val albumArt by produceState<Bitmap?>(initialValue = null, key1 = state.artworkVersion) {
        value = if (state.artworkVersion != null) {
            withContext(Dispatchers.IO) { AlbumArtLoader.loadFromDisk(context) }
        } else null
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh
        )
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(76.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center
                ) {
                    val bitmap = albumArt
                    if (bitmap != null && hasTrack) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = "Album art",
                            modifier = Modifier.fillMaxSize(),
                            contentScale = ContentScale.Crop
                        )
                    } else {
                        Icon(
                            painter = painterResource(R.drawable.ic_music_note),
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(32.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.width(14.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = when {
                            state.currentSource == "TV" -> "TV Audio"
                            hasTrack -> state.currentTrack.name
                            else -> "Nothing playing"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2
                    )
                    if (hasTrack && state.currentTrack.artist.isNotBlank()) {
                        Text(
                            text = state.currentTrack.artist,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                    if (state.activeZone.displayName.isNotBlank()) {
                        Spacer(modifier = Modifier.height(2.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                painter = painterResource(R.drawable.ic_speaker_device),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "${state.activeZone.displayName} · ${state.volume}%",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PlaybackStateBadge(state.playbackState, state.connectionMode)
                Spacer(modifier = Modifier.weight(1f))
                Button(onClick = if (sonosInstalled) onOpenSonos else onGetSonos) {
                    Icon(
                        Icons.Default.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(if (sonosInstalled) "Open Sonos" else "Get Sonos")
                }
            }
        }
    }
}

/** Non-interactive playback status badge (replaces dead clickable AssistChip). */
@Composable
private fun PlaybackStateBadge(playback: PlaybackState, mode: ConnectionMode) {
    val (label, dotColor) = when {
        mode == ConnectionMode.DISCONNECTED -> "Disconnected" to MaterialTheme.colorScheme.error
        playback == PlaybackState.PLAYING -> "Playing" to MaterialTheme.colorScheme.primary
        playback == PlaybackState.PAUSED -> "Paused" to MaterialTheme.colorScheme.tertiary
        playback == PlaybackState.TRANSITIONING -> "Loading…" to MaterialTheme.colorScheme.tertiary
        else -> "Stopped" to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLowest
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelLarge
            )
        }
    }
}

@Composable
private fun ConnectionPill(state: SonosWidgetState) {
    val connected = state.connectionMode != ConnectionMode.DISCONNECTED
    val dotColor = if (connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = if (connected) "Connected" else "Offline",
            style = MaterialTheme.typography.labelMedium
        )
    }
}

@Composable
private fun ConnectionCard(
    state: SonosWidgetState,
    uiState: CompanionUiState,
    onScan: () -> Unit,
    onEnableNotifications: () -> Unit
) {
    SectionCard(title = "Connection") {
        val method = when (state.connectionMode) {
            ConnectionMode.LOCAL_SSDP -> "Auto-discovery (SSDP)"
            ConnectionMode.LOCAL_MDNS -> "Auto-discovery (mDNS)"
            ConnectionMode.LOCAL_MANUAL_IP -> "Manual IP"
            ConnectionMode.CLOUD -> "Cloud API"
            ConnectionMode.DISCONNECTED -> null
        }

        if (method != null) {
            DetailRow("Room", state.activeZone.displayName.ifBlank { "—" })
            DetailRow("Speaker IP", uiState.connectedSpeakerIp ?: "—")
            DetailRow("Method", method)
        } else {
            Text(
                text = if (state.isOffline) "Offline — no local network or internet"
                else "Not connected to a speaker",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error
            )
        }

        Spacer(modifier = Modifier.height(10.dp))
        HorizontalDivider()
        Spacer(modifier = Modifier.height(10.dp))

        ChecklistRow("Wi-Fi connected", uiState.isOnWifi)
        ChecklistRow("Nearby devices permission", uiState.hasNearbyPermission)
        if (uiState.hasNotificationPermission) {
            ChecklistRow("Playback status notification", true)
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Playback status notification",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = "Optional — shows the current track in the status bar while playing",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = onEnableNotifications) {
                    Text("Allow")
                }
            }
        }

        if (!uiState.isOnWifi) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Auto-discovery requires Wi-Fi on the same network as your speakers",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        } else if (!uiState.hasNearbyPermission) {
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Grant \"Nearby devices\" permission in app settings for auto-discovery",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }

        Spacer(modifier = Modifier.height(12.dp))
        Button(
            onClick = onScan,
            enabled = !uiState.isScanning,
            modifier = Modifier.fillMaxWidth()
        ) {
            if (uiState.isScanning) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    color = MaterialTheme.colorScheme.onPrimary,
                    strokeWidth = 2.dp
                )
                Spacer(modifier = Modifier.width(8.dp))
            }
            Text(if (uiState.isScanning) "Scanning…" else "Scan for speakers")
        }

        val scanMessage = uiState.scanMessage
        if (scanMessage != null) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = scanMessage,
                style = MaterialTheme.typography.bodySmall,
                color = if (scanMessage.startsWith("Found") || scanMessage == "Connected")
                    MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.error
            )
        }
    }
}

@Composable
private fun SpeakersCard(
    state: SonosWidgetState,
    uiState: CompanionUiState,
    onRoomFollowModeChange: (SonosPreferences.RoomFollowMode) -> Unit,
    onSelectDefaultZone: (Zone) -> Unit,
    onClearDefaultZone: () -> Unit
) {
    SectionCard(title = "Speakers") {
        Text(
            text = "Widget room behavior",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "Stay with a selected room, or automatically follow the room that is playing.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            AssistChip(
                onClick = { onRoomFollowModeChange(SonosPreferences.RoomFollowMode.STAY_WITH_ROOM) },
                label = { Text("Stay with room") },
                leadingIcon = if (uiState.roomFollowMode == SonosPreferences.RoomFollowMode.STAY_WITH_ROOM) {
                    { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                } else null
            )
            AssistChip(
                onClick = { onRoomFollowModeChange(SonosPreferences.RoomFollowMode.FOLLOW_PLAYING_MUSIC) },
                label = { Text("Follow playing") },
                leadingIcon = if (uiState.roomFollowMode == SonosPreferences.RoomFollowMode.FOLLOW_PLAYING_MUSIC) {
                    { Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                } else null
            )
        }
        Spacer(modifier = Modifier.height(12.dp))
        if (state.zones.isEmpty()) {
            Text(
                text = "No speakers discovered yet. Tap \"Scan for speakers\" or add the widget to your home screen.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            Text(
                text = if (uiState.roomFollowMode == SonosPreferences.RoomFollowMode.STAY_WITH_ROOM)
                    "Tap the star to choose the room where the widget stays"
                else "Following the room currently playing music",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            state.zones.forEachIndexed { index, zone ->
                if (index > 0) HorizontalDivider()
                SpeakerRow(
                    zone = zone,
                    isActive = zone.id == state.activeZone.id,
                    isDefault = zone.id == uiState.defaultZoneId,
                    onToggleDefault = {
                        if (zone.id == uiState.defaultZoneId) onClearDefaultZone()
                        else onSelectDefaultZone(zone)
                    }
                )
            }
            if (uiState.defaultZoneName != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "Default room: ${uiState.defaultZoneName}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
    }
}

@Composable
private fun QuickPlayCard(
    favorites: List<Favorite>,
    quickPlayPicks: List<QuickPlayPolicy.Pick?>,
    onSelectQuickPlay: (Int, Favorite?) -> Unit
) {
    SectionCard(title = "Quick Play") {
        Text(
            text = "Two buttons the widget shows while nothing is playing. They play " +
                "Sonos Favorites, so anything you add to My Sonos in the Sonos app — " +
                "a YouTube Music playlist, a Pocket Casts filter — can be one.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(12.dp))
        if (favorites.isEmpty()) {
            Text(
                text = "No Sonos Favorites found yet. Add some in the Sonos app, then refresh.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            val autoFill = QuickPlayPolicy.resolve(favorites, List(QuickPlayPolicy.SLOT_COUNT) { null })
            quickPlayPicks.forEachIndexed { slot, pick ->
                if (slot > 0) Spacer(modifier = Modifier.height(8.dp))
                QuickPlayPicker(
                    label = "Button ${slot + 1}",
                    favorites = favorites,
                    pick = pick,
                    autoTitle = autoFill.getOrNull(slot)?.title,
                    onSelect = { onSelectQuickPlay(slot, it) }
                )
            }
        }
    }
}

@Composable
private fun SonosAccountCard(
    uiState: CompanionUiState,
    onSignIn: () -> Unit,
    onSignOut: () -> Unit
) {
    SectionCard(title = "Sonos Account") {
        if (uiState.isLoggedIn) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Signed in",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "Cloud control available when away from home",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                OutlinedButton(onClick = onSignOut) {
                    Text("Sign out")
                }
            }
        } else {
            Text(
                text = "Sign in to enable cloud control as a fallback when local discovery fails",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(12.dp))
            Button(
                onClick = onSignIn,
                enabled = uiState.accountState != AccountUiState.LOADING,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Sign in with Sonos")
            }
        }

        if (uiState.accountMessage.isNotBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            when (uiState.accountState) {
                AccountUiState.LOADING -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = uiState.accountMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                AccountUiState.SUCCESS -> Text(
                    text = uiState.accountMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
                AccountUiState.ERROR -> Text(
                    text = uiState.accountMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
                AccountUiState.IDLE -> {}
            }
        }
    }
}

@Composable
private fun ManualIpsCard(
    manualIps: List<String>,
    ipTestResults: Map<String, Boolean?>,
    onAddIp: (String) -> Unit,
    onRemoveIp: (String) -> Unit,
    onTestIp: (String) -> Unit
) {
    SectionCard(title = "Manual Speaker IPs") {
        Text(
            text = "Add speaker IPs if automatic discovery fails on your network",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(12.dp))

        manualIps.forEach { ip ->
            ManualIpRow(
                ip = ip,
                testResult = ipTestResults[ip],
                onTest = { onTestIp(ip) },
                onRemove = { onRemoveIp(ip) }
            )
            Spacer(modifier = Modifier.height(4.dp))
        }

        var newIp by remember { mutableStateOf("") }
        var showIpError by remember { mutableStateOf(false) }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            OutlinedTextField(
                value = newIp,
                onValueChange = {
                    newIp = it
                    showIpError = false
                },
                label = { Text("Speaker IP") },
                placeholder = { Text("192.168.1.100") },
                isError = showIpError,
                supportingText = if (showIpError) {
                    { Text("Invalid IP address") }
                } else null,
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(8.dp))
            IconButton(
                onClick = {
                    if (isValidIpAddress(newIp.trim())) {
                        onAddIp(newIp)
                        newIp = ""
                    } else {
                        showIpError = true
                    }
                }
            ) {
                Icon(Icons.Default.Add, contentDescription = "Add IP")
            }
        }
    }
}

@Composable
private fun MaintenanceCard(
    cacheSizeBytes: Long,
    onClearCache: () -> Unit,
    onRefreshWidget: () -> Unit
) {
    SectionCard(title = "Maintenance") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(text = "Image cache", style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = formatCacheSize(cacheSizeBytes),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            OutlinedButton(onClick = onClearCache) { Text("Clear") }
        }

        Spacer(modifier = Modifier.height(12.dp))
        OutlinedButton(onClick = onRefreshWidget, modifier = Modifier.fillMaxWidth()) {
            Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text("Refresh widget now")
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = title.uppercase(),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(12.dp))
            content()
        }
    }
}

@Composable
private fun DetailRow(label: String, value: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun ChecklistRow(label: String, ok: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (ok) Icons.Default.Check else Icons.Default.Close,
            contentDescription = null,
            tint = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(text = label, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun SonosUnavailableCard(onGetSonos: () -> Unit, onBack: () -> Unit) {
    SectionCard(title = "Open Sonos") {
        Text(
            text = "Sonos isn't installed or couldn't be opened. Install it to browse and manage your system.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(onClick = onBack, modifier = Modifier.weight(1f)) { Text("Back") }
            Button(onClick = onGetSonos, modifier = Modifier.weight(1f)) { Text("Get Sonos") }
        }
    }
}

@Composable
private fun RoomChooserCard(state: SonosWidgetState, onSwitchRoom: (Zone) -> Unit) {
    SectionCard(title = "Switch room") {
        if (state.zones.isEmpty()) {
            Text(
                text = "No rooms are available yet. Scan for speakers and try again.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            Text(
                text = "Choose a room for this widget. The full list remains available here when the widget is too small to show it.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(modifier = Modifier.height(8.dp))
            state.zones.forEachIndexed { index, zone ->
                if (index > 0) HorizontalDivider()
                TextButton(onClick = { onSwitchRoom(zone) }, modifier = Modifier.fillMaxWidth()) {
                    Icon(
                        painter = painterResource(R.drawable.ic_speaker_device),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = zone.displayName,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (zone.id == state.activeZone.id) FontWeight.Bold else FontWeight.Normal
                        )
                        if (zone.id == state.activeZone.id) {
                            Text(text = "Current widget room", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SpeakerRow(
    zone: Zone,
    isActive: Boolean,
    isDefault: Boolean,
    onToggleDefault: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            painter = painterResource(R.drawable.ic_speaker_device),
            contentDescription = null,
            tint = if (isActive) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = zone.displayName,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal
            )
            if (isActive) {
                Text(
                    text = "Active on widget",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
        }
        IconButton(onClick = onToggleDefault) {
            Icon(
                imageVector = Icons.Default.Star,
                contentDescription = if (isDefault) "Clear default room" else "Set as default room",
                tint = if (isDefault) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.outlineVariant
            )
        }
    }
}

@Composable
private fun ManualIpRow(
    ip: String,
    testResult: Boolean?,
    onTest: () -> Unit,
    onRemove: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = ip,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.weight(1f)
        )
        when (testResult) {
            null -> CircularProgressIndicator(modifier = Modifier.size(16.dp))
            true -> Icon(
                Icons.Default.Check,
                contentDescription = "Reachable",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp)
            )
            false -> Icon(
                Icons.Default.Close,
                contentDescription = "Unreachable",
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(20.dp)
            )
        }
        Spacer(modifier = Modifier.width(4.dp))
        TextButton(onClick = onTest) { Text("Test", style = MaterialTheme.typography.labelSmall) }
        IconButton(onClick = onRemove) {
            Icon(
                Icons.Default.Delete,
                contentDescription = "Remove IP",
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(20.dp)
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun QuickPlayPicker(
    label: String,
    favorites: List<Favorite>,
    pick: QuickPlayPolicy.Pick?,
    autoTitle: String?,
    onSelect: (Favorite?) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val missing = pick != null && QuickPlayPolicy.match(favorites, pick) == null
    val value = when {
        pick != null -> pick.title
        autoTitle != null -> "Automatic ($autoTitle)"
        else -> "Automatic"
    }

    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { expanded = it }
    ) {
        OutlinedTextField(
            value = value,
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            isError = missing,
            supportingText = if (missing) {
                { Text("No longer in your Sonos Favorites — this button is hidden") }
            } else null,
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded) },
            modifier = Modifier
                .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable)
                .fillMaxWidth()
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            DropdownMenuItem(
                text = { Text("Automatic (Sonos Favorites order)") },
                onClick = {
                    onSelect(null)
                    expanded = false
                }
            )
            favorites.forEach { favorite ->
                DropdownMenuItem(
                    text = { Text(favorite.title) },
                    onClick = {
                        onSelect(favorite)
                        expanded = false
                    }
                )
            }
        }
    }
}

private fun formatCacheSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "${bytes / 1024} KB"
    else -> "%.1f MB".format(bytes / (1024.0 * 1024.0))
}
