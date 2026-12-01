package com.sycamorecreek.sonoswidget.service

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import androidx.palette.graphics.Palette
import com.sycamorecreek.sonoswidget.widget.WidgetColorPalette

/**
 * Extracts background and accent colors from album art using AndroidX Palette.
 *
 * All widget foreground text/surfaces use white-alpha tokens from [WidgetTheme]
 * over the dimmed art background, so only [WidgetColorPalette.background]
 * (gradient fallback) and [WidgetColorPalette.accent] (active controls/chips)
 * need extraction.
 */
object ThemeExtractor {

    private const val TAG = "ThemeExtractor"
    private val DEFAULT_PALETTE = WidgetColorPalette()

    private const val DEFAULT_BG = 0xFF1E1E2E.toInt()
    private const val DEFAULT_ACCENT = 0xFF6C63FF.toInt()

    fun extractFromBitmap(bitmap: Bitmap): WidgetColorPalette {
        return try {
            val palette = Palette.from(bitmap)
                .maximumColorCount(16)
                .generate()

            val bgSwatch = palette.darkMutedSwatch
                ?: palette.mutedSwatch
                ?: palette.darkVibrantSwatch
            val bgColor = if (bgSwatch != null) darkenColor(bgSwatch.rgb, 0.7f) else DEFAULT_BG

            val accentSwatch = palette.vibrantSwatch
                ?: palette.lightVibrantSwatch
                ?: palette.mutedSwatch
            val accentColor = accentSwatch?.rgb ?: DEFAULT_ACCENT

            WidgetColorPalette(
                background = colorToHex(bgColor),
                accent = colorToHex(accentColor)
            )
        } catch (e: Exception) {
            Log.e(TAG, "Palette extraction failed", e)
            DEFAULT_PALETTE
        }
    }

    private fun darkenColor(color: Int, factor: Float): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(color, hsv)
        hsv[2] = (hsv[2] * factor).coerceIn(0f, 1f)
        hsv[1] = (hsv[1] * 1.1f).coerceIn(0f, 1f)
        return Color.HSVToColor(Color.alpha(color), hsv)
    }

    private fun colorToHex(color: Int): String = String.format("#%06X", color and 0x00FFFFFF)
}
