package com.sycamorecreek.sonoswidget.app

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.net.toUri

/** Shared launcher for the official Sonos S2/S1 apps and Play Store listing. */
internal object SonosAppLauncher {

    private const val TAG = "SonosAppLauncher"
    const val SONOS_S2_PACKAGE = "com.sonos.acr2"
    const val SONOS_S1_PACKAGE = "com.sonos.acr"

    fun isSonosInstalled(context: Context): Boolean =
        context.packageManager.getLaunchIntentForPackage(SONOS_S2_PACKAGE) != null ||
            context.packageManager.getLaunchIntentForPackage(SONOS_S1_PACKAGE) != null

    fun launchSonosApp(context: Context): Boolean =
        tryLaunchPackage(context, SONOS_S2_PACKAGE) ||
            tryLaunchPackage(context, SONOS_S1_PACKAGE)

    fun openSonosStore(context: Context) {
        try {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, "market://details?id=$SONOS_S2_PACKAGE".toUri())
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (_: Exception) {
            try {
                context.startActivity(
                    Intent(
                        Intent.ACTION_VIEW,
                        "https://play.google.com/store/apps/details?id=$SONOS_S2_PACKAGE".toUri()
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (webError: Exception) {
                Log.e(TAG, "Failed to open Sonos store listing", webError)
            }
        }
    }

    private fun tryLaunchPackage(context: Context, packageName: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            Log.d(TAG, "Launched $packageName")
            true
        } catch (e: Exception) {
            Log.w(TAG, "Failed to launch $packageName", e)
            false
        }
    }
}
