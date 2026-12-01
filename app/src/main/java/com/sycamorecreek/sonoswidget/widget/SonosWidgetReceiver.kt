package com.sycamorecreek.sonoswidget.widget

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import com.sycamorecreek.sonoswidget.service.PlaybackService
import com.sycamorecreek.sonoswidget.service.WidgetRefreshWorker
import com.sycamorecreek.sonoswidget.service.WifiReconnectWorker

/**
 * BroadcastReceiver that handles widget lifecycle events.
 * Registered in AndroidManifest.xml with the APPWIDGET_UPDATE action.
 *
 * Manages the PlaybackService lifecycle:
 *   - onEnabled():  First widget placed → start foreground service
 *   - onDisabled(): Last widget removed → stop foreground service
 *   - onReceive():  Ensures service is running on any widget event
 */
class SonosWidgetReceiver : GlanceAppWidgetReceiver() {

    companion object {
        private const val TAG = "SonosWidgetReceiver"
    }

    override val glanceAppWidget: GlanceAppWidget = SonosWidget()

    /**
     * Called when the first widget instance is placed on the home screen.
     * Starts the foreground service to begin polling.
     */
    override fun onEnabled(context: Context) {
        super.onEnabled(context)
        Log.d(TAG, "First widget placed — starting PlaybackService")
        PlaybackService.start(context)
    }

    /**
     * Called when the last widget instance is removed from the home screen.
     * Stops the foreground service and cancels the periodic worker since
     * there are no widgets to update.
     */
    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        Log.d(TAG, "Last widget removed — stopping PlaybackService and WorkManager")
        PlaybackService.stop(context)
        WidgetRefreshWorker.cancel(context)
        WifiReconnectWorker.cancel(context)
    }

    /**
     * Called on every widget broadcast (update, enabled, disabled, etc.).
     *
     * Background APPWIDGET_UPDATE broadcasts must not attempt to start a
     * foreground service (Android 12+ throws ForegroundServiceStartNotAllowedException
     * and it would fight the 5-minute idle teardown). When the service is
     * already active we nudge it; otherwise we refresh cleanly via WorkManager.
     */
    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)

        if (intent.action == "android.appwidget.action.APPWIDGET_UPDATE") {
            if (PlaybackService.isRunning) {
                Log.d(TAG, "Widget update broadcast — nudging active PlaybackService")
                PlaybackService.pollNow(context)
            } else {
                Log.d(TAG, "Widget update broadcast — scheduling background WorkManager refresh")
                WidgetRefreshWorker.schedule(context)
                WidgetRefreshWorker.refreshOnce(context)
            }
        }
    }
}
