package com.sycamorecreek.sonoswidget.widget

import android.content.Context
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log

/**
 * Provides haptic feedback for widget control interactions (minSdk 35+).
 *
 * Uses [VibrationEffect.Composition] haptic primitives for tactile
 * differentiation, falling back to one-shot vibration only when a device's
 * vibrator hardware does not report support for a given primitive.
 */
object HapticHelper {

    private const val TAG = "HapticHelper"

    private const val DURATION_CONFIRM_MS = 30L
    private const val DURATION_CLICK_MS = 15L
    private const val DURATION_RAMP_MS = 20L

    private const val AMPLITUDE_CONFIRM = 80
    private const val AMPLITUDE_CLICK = 180
    private const val AMPLITUDE_RAMP = 60

    /** Soft pulse for play/pause and zone selection. */
    fun playConfirm(context: Context) = vibrate(context, HapticType.CONFIRM)

    /** Sharp tick for skip forward/back. */
    fun playClick(context: Context) = vibrate(context, HapticType.CLICK)

    /** Gentle bump for volume adjustments. */
    fun playRamp(context: Context) = vibrate(context, HapticType.RAMP)

    private enum class HapticType { CONFIRM, CLICK, RAMP }

    private fun vibrate(context: Context, type: HapticType) {
        try {
            val manager = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            val vibrator = manager?.defaultVibrator ?: return
            vibrator.vibrate(createEffect(type, vibrator))
        } catch (e: Exception) {
            Log.w(TAG, "Haptic feedback failed", e)
        }
    }

    private fun createEffect(type: HapticType, vibrator: Vibrator): VibrationEffect {
        val primitiveId = when (type) {
            HapticType.CONFIRM -> VibrationEffect.Composition.PRIMITIVE_CLICK
            HapticType.CLICK -> VibrationEffect.Composition.PRIMITIVE_TICK
            HapticType.RAMP -> VibrationEffect.Composition.PRIMITIVE_LOW_TICK
        }
        if (!vibrator.areAllPrimitivesSupported(primitiveId)) {
            val (duration, amplitude) = when (type) {
                HapticType.CONFIRM -> DURATION_CONFIRM_MS to AMPLITUDE_CONFIRM
                HapticType.CLICK -> DURATION_CLICK_MS to AMPLITUDE_CLICK
                HapticType.RAMP -> DURATION_RAMP_MS to AMPLITUDE_RAMP
            }
            return VibrationEffect.createOneShot(duration, amplitude)
        }

        val scale = when (type) {
            HapticType.CONFIRM -> 0.6f
            HapticType.CLICK -> 1.0f
            HapticType.RAMP -> 0.4f
        }
        return VibrationEffect.startComposition()
            .addPrimitive(primitiveId, scale)
            .compose()
    }
}
