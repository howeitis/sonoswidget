package com.sycamorecreek.sonoswidget.service

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.util.Log

/**
 * Monitors network connectivity changes and triggers [PlaybackService]
 * re-discovery when a new Wi-Fi or cellular internet network becomes available.
 *
 * Intentionally avoids reacting to noisy `onCapabilitiesChanged` RSSI/link-speed
 * ticks so disconnect exponential backoff is preserved when attached to a
 * non-home Wi-Fi network.
 */
class NetworkChangeReceiver(
    private val context: Context,
    private val onNetworkAvailable: () -> Unit
) {

    companion object {
        private const val TAG = "NetworkChangeReceiver"
    }

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private var registered = false
    @Volatile private var lastNetworkHandle: Long = -1L

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val handle = network.networkHandle
            if (handle == lastNetworkHandle) return
            lastNetworkHandle = handle
            Log.d(TAG, "New network available ($handle) — triggering re-discovery")
            onNetworkAvailable()
        }

        override fun onLost(network: Network) {
            if (network.networkHandle == lastNetworkHandle) {
                lastNetworkHandle = -1L
            }
        }
    }

    fun register() {
        if (registered) return
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        connectivityManager.registerNetworkCallback(request, networkCallback)
        registered = true
        Log.d(TAG, "Network callback registered")
    }

    fun unregister() {
        if (!registered) return
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Network callback was not registered", e)
        }
        lastNetworkHandle = -1L
        registered = false
        Log.d(TAG, "Network callback unregistered")
    }
}
