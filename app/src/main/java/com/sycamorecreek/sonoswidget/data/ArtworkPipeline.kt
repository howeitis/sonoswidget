package com.sycamorecreek.sonoswidget.data

import android.util.Log
import com.sycamorecreek.sonoswidget.widget.WidgetColorPalette

/**
 * Coordinates album-art caching, palette extraction, blurred background
 * rendering, and narrow [WidgetStateRevisionPolicy.Field.ARTWORK] publication.
 *
 * Skips all I/O and widget writes when the published artwork already matches
 * the current track, and guards against stale writes if the track or room
 * changed while artwork was downloading.
 */
internal class ArtworkPipeline(
    private val artworkStore: ArtworkStore,
    private val session: RepositorySessionState,
    private val statePublisher: WidgetStatePublisher
) {

    companion object {
        private const val TAG = "ArtworkPipeline"
    }

    @Volatile var publishedArtworkVersion: String? = null
        private set
    @Volatile private var lastPaletteArtUrl: String? = null
    @Volatile private var cachedPalette: WidgetColorPalette? = null

    suspend fun enrichArtworkAndPublish(
        artUrl: String?,
        artworkVersion: String,
        speakerIp: String?,
        enrichmentSnapshot: WidgetStateRevisionPolicy.Snapshot,
        isStillCurrent: () -> Boolean
    ) {
        val currentState = statePublisher.current
        // Fast path: artwork, palette, and background are already up to date.
        if (!artUrl.isNullOrBlank() &&
            artworkVersion == publishedArtworkVersion &&
            artUrl == lastPaletteArtUrl &&
            cachedPalette != null &&
            currentState.artworkVersion == artworkVersion
        ) {
            return
        }
        if (artUrl.isNullOrBlank() &&
            publishedArtworkVersion == null &&
            currentState.artworkVersion == null
        ) {
            return
        }

        Log.d(TAG, "Album art URL: ${artUrl ?: "(null)"}")
        val reuseCachedPalette = !artUrl.isNullOrBlank() &&
            artUrl == lastPaletteArtUrl &&
            cachedPalette != null
        val palette = artworkStore.loadExtractAndRender(
            artUrl = artUrl,
            speakerIp = speakerIp,
            artworkVersion = artworkVersion,
            cachedPalette = cachedPalette,
            reuseCachedPalette = reuseCachedPalette
        )
        Log.d(TAG, "Album art loaded: ${palette != null}")

        val updatedState = if (palette != null) {
            cachedPalette = palette
            lastPaletteArtUrl = artUrl
            publishedArtworkVersion = artworkVersion
            val currentForArtwork = statePublisher.current
            if (session.artworkVersionFor(currentForArtwork) != artworkVersion) return
            currentForArtwork.copy(colorPalette = palette, artworkVersion = artworkVersion)
        } else {
            val currentForArtwork = statePublisher.current
            if (session.artworkVersionFor(currentForArtwork) != artworkVersion) return
            publishedArtworkVersion = null
            cachedPalette = null
            lastPaletteArtUrl = null
            artworkStore.clearBackground()
            currentForArtwork.copy(artworkVersion = null)
        }

        if (!isStillCurrent()) return
        if (statePublisher.isFieldUnchanged(enrichmentSnapshot, WidgetStateRevisionPolicy.Field.ARTWORK)) {
            statePublisher.publish(updatedState, setOf(WidgetStateRevisionPolicy.Field.ARTWORK))
        }
    }
}
