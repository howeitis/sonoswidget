package com.sycamorecreek.sonoswidget.sonos.local

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import com.sycamorecreek.sonoswidget.sonos.awaitResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Discovers Sonos speakers via SSDP M-SEARCH (UPnP).
 *
 * Sends a multicast M-SEARCH for urn:schemas-upnp-org:device:ZonePlayer:1,
 * collects LOCATION responses, then fetches each device description XML
 * to extract speaker identity (name, UDN, model).
 *
 * Requires a WifiManager.MulticastLock to be held during the scan,
 * as Android aggressively restricts background multicast on Wi-Fi.
 */
class SsdpDiscovery(
    baseHttpClient: OkHttpClient = OkHttpClient()
) {

    companion object {
        private const val TAG = "SsdpDiscovery"
        private const val SSDP_ADDRESS = "239.255.255.250"
        private const val SSDP_PORT = 1900
        private const val SEARCH_TARGET = "urn:schemas-upnp-org:device:ZonePlayer:1"
        private const val INITIAL_TIMEOUT_MS = 1500
        private const val SUBSEQUENT_TIMEOUT_MS = 500
    }

    private val httpClient = baseHttpClient.newBuilder()
        .connectTimeout(1, TimeUnit.SECONDS)
        .readTimeout(1, TimeUnit.SECONDS)
        .build()

    suspend fun discover(context: Context): List<DiscoveredSpeaker> = withContext(Dispatchers.IO) {
        val wifiManager =
            context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val multicastLock = wifiManager.createMulticastLock("SonosWidgetSsdp")

        try {
            multicastLock.setReferenceCounted(true)
            multicastLock.acquire()
            Log.d(TAG, "MulticastLock acquired, sending M-SEARCH")

            val locations = collectSsdpResponses()
            Log.d(TAG, "Collected ${locations.size} unique LOCATION(s)")

            if (locations.isEmpty()) return@withContext emptyList()

            // Fetch device descriptions in parallel (fast on LAN, ~50ms each)
            coroutineScope {
                locations.map { url ->
                    async { fetchDeviceDescription(url) }
                }.awaitAll().filterNotNull()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "SSDP discovery error", e)
            emptyList()
        } finally {
            if (multicastLock.isHeld) {
                multicastLock.release()
                Log.d(TAG, "MulticastLock released")
            }
        }
    }

    /**
     * Sends M-SEARCH and collects unique LOCATION URLs from responses.
     * Closes the socket immediately if the coroutine is cancelled (e.g. mDNS
     * won the race), releasing MulticastLock without waiting out soTimeout.
     */
    private suspend fun collectSsdpResponses(): List<String> = coroutineScope {
        val locations = mutableSetOf<String>()
        val socket = MulticastSocket(null)
        val cancelHandle = coroutineContext.job.invokeOnCompletion {
            runCatching { socket.close() }
        }

        try {
            socket.reuseAddress = true
            socket.soTimeout = INITIAL_TIMEOUT_MS
            socket.bind(InetSocketAddress(0))

            val message = buildMSearchMessage()
            val group = InetAddress.getByName(SSDP_ADDRESS)
            val packet = DatagramPacket(message.toByteArray(), message.length, group, SSDP_PORT)
            // Send twice — some Wi-Fi radios drop the first multicast packet during wake-up
            socket.send(packet)
            kotlinx.coroutines.delay(20)
            socket.send(packet)
            Log.d(TAG, "M-SEARCH sent (x2) to $SSDP_ADDRESS:$SSDP_PORT")

            val buffer = ByteArray(4096)
            var receivedFirst = false

            while (true) {
                try {
                    val response = DatagramPacket(buffer, buffer.size)
                    socket.receive(response)
                    val text = String(response.data, 0, response.length)

                    val location = parseLocation(text)
                    if (location != null && locations.add(location)) {
                        Log.d(TAG, "SSDP response: LOCATION=$location")

                        if (!receivedFirst) {
                            receivedFirst = true
                            socket.soTimeout = SUBSEQUENT_TIMEOUT_MS
                        }
                    }
                } catch (_: SocketTimeoutException) {
                    break
                } catch (_: SocketException) {
                    break
                }
            }
        } finally {
            cancelHandle.dispose()
            runCatching { socket.close() }
        }

        locations.toList()
    }

    private fun buildMSearchMessage(): String {
        return "M-SEARCH * HTTP/1.1\r\n" +
            "HOST: $SSDP_ADDRESS:$SSDP_PORT\r\n" +
            "MAN: \"ssdp:discover\"\r\n" +
            "MX: 2\r\n" +
            "ST: $SEARCH_TARGET\r\n" +
            "\r\n"
    }

    private fun parseLocation(response: String): String? {
        return response.lines()
            .firstOrNull { it.startsWith("LOCATION:", ignoreCase = true) }
            ?.substringAfter(":")
            ?.trim()
    }

    /**
     * Fetches the UPnP device description XML from a speaker's LOCATION URL
     * (e.g. http://192.168.1.10:1400/xml/device_description.xml) and parses
     * out the speaker identity fields.
     */
    private suspend fun fetchDeviceDescription(locationUrl: String): DiscoveredSpeaker? {
        return try {
            val request = Request.Builder().url(locationUrl).build()
            httpClient.newCall(request).awaitResponse().use { response ->
                val xml = response.body?.string() ?: return null
                val url = URL(locationUrl)
                parseDeviceXml(xml, url.host, url.port.takeIf { it > 0 } ?: 1400)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Failed to fetch device description from $locationUrl", e)
            null
        }
    }

    private fun parseDeviceXml(xml: String, ip: String, port: Int): DiscoveredSpeaker? {
        val tags = SonosXmlParser.extractTags(
            xml,
            setOf("friendlyName", "UDN", "modelName", "modelNumber")
        )
        val friendlyName = tags["friendlyName"]?.takeIf { it.isNotBlank() } ?: return null
        val udn = tags["UDN"]?.takeIf { it.isNotBlank() } ?: return null
        val modelName = tags["modelName"]?.takeIf { it.isNotBlank() }
        val modelNumber = tags["modelNumber"]?.takeIf { it.isNotBlank() }

        // Sonos friendlyName format: "Room Name - Model Name"
        val displayName = friendlyName.substringBefore(" - ").trim()
            .ifEmpty { friendlyName }

        return DiscoveredSpeaker(
            ip = ip,
            port = port,
            id = udn,
            displayName = displayName,
            modelName = modelName,
            modelNumber = modelNumber
        )
    }

}
