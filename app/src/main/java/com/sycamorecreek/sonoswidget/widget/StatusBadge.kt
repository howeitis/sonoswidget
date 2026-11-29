package com.sycamorecreek.sonoswidget.widget

import android.graphics.Bitmap
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceComposable
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.action.clickable
import androidx.glance.appwidget.LinearProgressIndicator
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.appwidget.cornerRadius
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.ContentScale
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.semantics.contentDescription
import androidx.glance.semantics.semantics
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider

/**
 * Album art thumbnail with TV/music/speaker fallbacks and tap-to-open Sonos.
 * Used by all widget layouts.
 */
@GlanceComposable
@androidx.compose.runtime.Composable
fun AlbumArtWithBadge(
    albumArt: Bitmap?,
    state: SonosWidgetState,
    size: Dp,
    hasTrack: Boolean
) {
    val cornerRadius = if (size >= 100.dp) 18.dp else 14.dp
    Box(
        modifier = GlanceModifier
            .size(size)
            .cornerRadius(cornerRadius)
            .background(WidgetTheme.Glass)
            .clickable(actionRunCallback<OpenSonosAppAction>()),
        contentAlignment = Alignment.Center
    ) {
        if (state.currentSource == "TV") {
            ThemedIcon(
                resId = com.sycamorecreek.sonoswidget.R.drawable.ic_tv,
                size = if (size >= 100.dp) 56.dp else 36.dp,
                tint = WidgetTheme.TextSecondary,
                contentDescription = "TV — tap to open Sonos"
            )
        } else if (albumArt != null) {
            Image(
                provider = ImageProvider(albumArt),
                contentDescription = state.currentTrack.album.ifBlank {
                    "Album art — tap to open Sonos"
                },
                modifier = GlanceModifier
                    .size(size)
                    .cornerRadius(cornerRadius),
                contentScale = ContentScale.Crop
            )
        } else {
            val placeholderLabel = if (hasTrack) "Music note — tap to open Sonos"
                else "Speaker — tap to open Sonos"
            ThemedIcon(
                resId = if (hasTrack) com.sycamorecreek.sonoswidget.R.drawable.ic_music_note
                    else com.sycamorecreek.sonoswidget.R.drawable.ic_speaker_device,
                size = if (size >= 100.dp) 44.dp else 30.dp,
                tint = WidgetTheme.TextTertiary,
                contentDescription = placeholderLabel
            )
        }
    }
}

/**
 * Inline error banner displayed at the top of the widget.
 * Auto-dismissed after 5 seconds by the service (via errorMessage = null).
 */
@GlanceComposable
@androidx.compose.runtime.Composable
fun InlineErrorBanner(
    message: String,
    action: androidx.glance.action.Action? = null
) {
    val baseModifier = GlanceModifier
        .fillMaxWidth()
        .cornerRadius(12.dp)
        .background(WidgetTheme.ErrorSurface)
        .padding(horizontal = 12.dp, vertical = 6.dp)
    Box(
        modifier = if (action == null) baseModifier else baseModifier.clickable(action),
        contentAlignment = Alignment.CenterStart
    ) {
        Text(
            text = if (action == null) message else "$message. Tap to check status.",
            style = TextStyle(
                color = ColorProvider(WidgetTheme.TextPrimary),
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium
            ),
            maxLines = 2
        )
    }
}

/**
 * One-time inline hint for local network permission denied.
 */
@GlanceComposable
@androidx.compose.runtime.Composable
fun PermissionHintBanner() {
    Box(
        modifier = GlanceModifier
            .fillMaxWidth()
            .cornerRadius(12.dp)
            .background(WidgetTheme.Glass)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.CenterStart
    ) {
        Text(
            text = "Local control unavailable — grant network permission in Settings for faster response",
            style = TextStyle(
                color = ColorProvider(WidgetTheme.TextSecondary),
                fontSize = 10.sp
            ),
            maxLines = 2
        )
    }
}

// ──────────────────────────────────────────────
// Static Progress Bar
// ──────────────────────────────────────────────

/**
 * Non-animated progress bar that shows the current playback position using
 * Glance's native [LinearProgressIndicator] (zero bitmap allocation / Binder
 * bitmap IPC).
 */
@GlanceComposable
@androidx.compose.runtime.Composable
fun StaticProgressBar(
    elapsedMs: Long,
    durationMs: Long,
    fillColor: Color = WidgetTheme.TextPrimary,
    trackColor: Color = WidgetTheme.ProgressTrack,
    barHeight: Dp = 4.dp,
    showTimeLabels: Boolean = false
) {
    // Guard: don't render if no valid duration
    if (durationMs <= 0L) return

    val fraction = (elapsedMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)

    Column(modifier = GlanceModifier.fillMaxWidth()) {
        LinearProgressIndicator(
            progress = fraction,
            modifier = GlanceModifier
                .fillMaxWidth()
                .height(barHeight)
                .cornerRadius(barHeight / 2)
                .semantics { contentDescription = "Track progress: ${(fraction * 100).toInt()}%" },
            color = ColorProvider(fillColor),
            backgroundColor = ColorProvider(trackColor)
        )

        // Time labels (elapsed / remaining)
        if (showTimeLabels) {
            Spacer(modifier = GlanceModifier.height(3.dp))
            Row(modifier = GlanceModifier.fillMaxWidth()) {
                Text(
                    text = formatDuration(elapsedMs),
                    style = TextStyle(
                        color = ColorProvider(WidgetTheme.TextTertiary),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium
                    )
                )
                Spacer(modifier = GlanceModifier.defaultWeight())
                Text(
                    text = "-${formatDuration((durationMs - elapsedMs).coerceAtLeast(0L))}",
                    style = TextStyle(
                        color = ColorProvider(WidgetTheme.TextTertiary),
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium
                    )
                )
            }
        }
    }
}

/**
 * Formats a duration in milliseconds to a human-readable string.
 *
 * - Under 1 hour: "m:ss" (e.g., "3:42")
 * - 1 hour or more: "h:mm:ss" (e.g., "1:05:30")
 */
fun formatDuration(ms: Long): String {
    if (ms < 0) return "0:00"
    val totalSeconds = ms / 1000
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    return if (hours > 0) {
        "$hours:${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')}"
    } else {
        "$minutes:${seconds.toString().padStart(2, '0')}"
    }
}
