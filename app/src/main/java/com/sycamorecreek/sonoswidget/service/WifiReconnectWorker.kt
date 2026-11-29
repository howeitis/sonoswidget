package com.sycamorecreek.sonoswidget.service

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.sycamorecreek.sonoswidget.data.SonosRepository
import com.sycamorecreek.sonoswidget.widget.PlaybackState

/**
 * One-shot reconnect worker that fires as soon as an unmetered (Wi-Fi)
 * network becomes available.
 *
 * This closes the biggest connectivity gap: when the phone leaves home,
 * the polling service eventually tears down after its idle window, and the
 * only thing left is the 15-minute [WidgetRefreshWorker] — meaning the
 * widget could show "disconnected" for up to 15 minutes after walking back
 * in the door. WorkManager's network constraint turns Wi-Fi reattachment
 * itself into the wake-up signal, so the widget reconnects within seconds
 * of the phone rejoining the home network.
 *
 * Armed by [SonosRepository.pushDisconnectedState] every time the widget
 * enters a disconnected state (idempotent — unique work with KEEP policy).
 * On fire: reconnect (the saved-IP fast path makes this a single unicast
 * probe), push fresh state to the widget, and if music is playing, try to
 * resume the foreground polling service so the widget stays live.
 */
class WifiReconnectWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    companion object {
        private const val TAG = "WifiReconnectWorker"
        private const val UNIQUE_WORK_NAME = "sonos_wifi_reconnect"
        private const val MAX_RETRY_ATTEMPTS = 3

        /**
         * Schedules the reconnect to run once Wi-Fi is available.
         * Safe to call repeatedly — KEEP policy preserves the pending request.
         */
        fun scheduleOnWifiAvailable(context: Context) {
            val request = OneTimeWorkRequestBuilder<WifiReconnectWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.UNMETERED)
                        .build()
                )
                .build()

            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_WORK_NAME,
                ExistingWorkPolicy.KEEP,
                request
            )
            Log.d(TAG, "Wi-Fi reconnect armed")
        }

        /** Cancels any pending Wi-Fi reconnect job (e.g., when the last widget is removed). */
        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
            Log.d(TAG, "Wi-Fi reconnect cancelled")
        }
    }

    override suspend fun doWork(): Result {
        Log.d(TAG, "Wi-Fi available — attempting reconnect")

        return try {
            val repo = SonosRepository.getInstance(applicationContext)

            val state = repo.pollAndUpdate()
            if (state?.connectionMode == com.sycamorecreek.sonoswidget.widget.ConnectionMode.DISCONNECTED) {
                if (runAttemptCount >= MAX_RETRY_ATTEMPTS) {
                    Log.d(TAG, "Reconnect gave up after ${runAttemptCount + 1} attempts on this Wi-Fi")
                    return Result.success()
                }
                Log.d(TAG, "Reconnect failed — no speaker reachable yet (attempt ${runAttemptCount + 1})")
                // Re-arm a bounded number of times: the constraint may have fired
                // while home Wi-Fi was still settling, without retrying forever on work Wi-Fi.
                return Result.retry()
            }

            Log.d(TAG, "Reconnected — widget state refreshed")

            // If music is playing, bring the foreground service back so the
            // widget updates at full cadence. Starting an FGS from a worker
            // can be disallowed depending on app standby state — the widget
            // state is already fresh either way, so failure is non-fatal.
            if (state?.playbackState == PlaybackState.PLAYING) {
                try {
                    PlaybackService.start(applicationContext)
                } catch (e: Exception) {
                    Log.w(TAG, "Could not restart polling service from background: ${e.message}")
                }
            }

            Result.success()
        } catch (e: Exception) {
            Log.e(TAG, "Wi-Fi reconnect failed", e)
            Result.retry()
        }
    }
}
