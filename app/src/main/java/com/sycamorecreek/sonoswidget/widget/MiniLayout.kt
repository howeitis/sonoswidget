package com.sycamorecreek.sonoswidget.widget

import android.graphics.Bitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.GlanceComposable
import androidx.glance.GlanceModifier
import androidx.glance.action.actionParametersOf
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.layout.Alignment
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.sycamorecreek.sonoswidget.R

/**
 * Mini (~240x80dp) immersive widget layout for the lock screen and
 * hyper-compact grid placements.
 */
@GlanceComposable
@androidx.compose.runtime.Composable
fun MiniLayout(
    state: SonosWidgetState = SonosWidgetState(),
    albumArt: Bitmap? = null,
    background: Bitmap? = null
) {
    val presentation = WidgetPresentationModel.from(state, compactSearchingCopy = true)

    ImmersiveSurface(background = background, palette = state.colorPalette) {
        Row(
            modifier = GlanceModifier
                .fillMaxSize()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AlbumArtWithBadge(
                albumArt = albumArt,
                state = state,
                size = 56.dp,
                hasTrack = presentation.hasTrack
            )

            Spacer(modifier = GlanceModifier.width(10.dp))

            Column(modifier = GlanceModifier.defaultWeight()) {
                Text(
                    text = presentation.title,
                    style = TextStyle(
                        color = ColorProvider(WidgetTheme.TextPrimary),
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Bold
                    ),
                    maxLines = 1
                )
                Spacer(modifier = GlanceModifier.height(2.dp))
                Text(
                    text = presentation.miniSubtitle,
                    style = TextStyle(
                        color = ColorProvider(WidgetTheme.TextSecondary),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    ),
                    maxLines = 1
                )
            }

            Spacer(modifier = GlanceModifier.width(8.dp))

            if (IdleActionsPolicy.showFindPlaying(state)) {
                GlassIconButton(
                    resId = R.drawable.ic_search,
                    contentDescription = "Search every room for something playing",
                    action = actionRunCallback<FindPlayingAction>(),
                    boxSize = 36.dp,
                    iconSize = 18.dp,
                    tint = WidgetTheme.TextSecondary,
                    glass = true
                )
                Spacer(modifier = GlanceModifier.width(6.dp))
            }

            PlayPauseButton(
                isPlaying = state.playbackState == PlaybackState.PLAYING,
                enabled = !presentation.controlsDisabled && state.capabilities.canPlayPause,
                action = actionRunCallback<PlayPauseAction>(
                    actionParametersOf(TARGET_ZONE_KEY to state.activeZone.id)
                ),
                size = 40.dp,
                iconSize = 20.dp
            )
        }
    }
}
