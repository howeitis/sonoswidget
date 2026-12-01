package com.sycamorecreek.sonoswidget.sonos.local

import android.util.Log
import com.sycamorecreek.sonoswidget.sonos.awaitResponse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * UPnP GENA (General Event Notification Architecture) event subscriber for
 * local Sonos speakers.
 *
 * Opens a lightweight ephemeral TCP listener on the phone's Wi-Fi IPv4 address
 * and sends UPnP `SUBSCRIBE` requests to the active group coordinator's
 * AVTransport, RenderingControl, GroupRenderingControl, and ZoneGroupTopology
 * event endpoints.
 *
 * When any control surface (Sonos app, Spotify Connect, AirPlay, hardware
 * buttons) changes state, Sonos pushes an HTTP `NOTIFY` within ~100ms, which
 * emits a [GenaEvent] so [com.sycamorecreek.sonoswidget.service.PlaybackService]
 * wakes immediately.
 *
 * Safety invariant: [isReceivingEvents] only becomes `true` after an actual
 * `NOTIFY` callback with a matching `SID` arrives over LAN. On restrictive
 * Wi-Fi networks (AP isolation / inbound firewall), [isReceivingEvents] stays
 * `false` and `PlaybackService` keeps standard adaptive polling transparently.
 */
class SonosGenaSubscriber(
    baseHttpClient: OkHttpClient = OkHttpClient(),
    private val requestedTimeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    private val minRenewIntervalMs: Long = DEFAULT_MIN_RENEW_INTERVAL_MS,
    private val services: List<GenaService> = GenaService.entries
) {

    enum class GenaService(val eventSubPath: String, val callbackKey: String) {
        AV_TRANSPORT("/MediaRenderer/AVTransport/Event", "avtransport"),
        RENDERING_CONTROL("/MediaRenderer/RenderingControl/Event", "rendering"),
        GROUP_RENDERING_CONTROL("/MediaRenderer/GroupRenderingControl/Event", "grouprendering"),
        ZONE_GROUP_TOPOLOGY("/ZoneGroupTopology/Event", "topology");

        companion object {
            fun fromCallbackPath(path: String): GenaService? {
                val key = path.substringAfterLast('/').substringBefore('?')
                return entries.firstOrNull { it.callbackKey == key }
            }
        }
    }

    data class GenaEvent(
        val service: GenaService,
        val sid: String,
        val seq: Long,
        val body: String
    )

    private data class Target(val speakerIp: String, val speakerPort: Int, val localIp: String)

    private data class ActiveSubscription(
        val service: GenaService,
        val sid: String,
        val timeoutSeconds: Int
    )

    companion object {
        private const val TAG = "SonosGenaSubscriber"
        private const val DEFAULT_TIMEOUT_SECONDS = 1800
        private const val DEFAULT_MIN_RENEW_INTERVAL_MS = 30_000L
        private const val MAX_HEADER_BYTES = 8 * 1024
        private const val MAX_BODY_BYTES = 256 * 1024
        private const val SOCKET_READ_TIMEOUT_MS = 3_000
        private const val UNSUBSCRIBE_TIMEOUT_MS = 1_500L
        private val HTTP_200_OK = (
            "HTTP/1.1 200 OK\r\n" +
                "Content-Length: 0\r\n" +
                "Connection: close\r\n\r\n"
            ).toByteArray(StandardCharsets.US_ASCII)

        internal fun parseTimeoutSeconds(headerValue: String?, fallback: Int = DEFAULT_TIMEOUT_SECONDS): Int {
            if (headerValue.isNullOrBlank()) return fallback
            val trimmed = headerValue.trim()
            if (trimmed.equals("infinite", ignoreCase = true)) return fallback
            val number = trimmed.removePrefix("Second-").removePrefix("second-").trim().toIntOrNull()
                ?: return fallback
            return number.coerceIn(60, 3600)
        }
    }

    private val httpClient: OkHttpClient = baseHttpClient.newBuilder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .writeTimeout(2, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycleMutex = Mutex()

    private val _events = MutableSharedFlow<GenaEvent>(
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val events: SharedFlow<GenaEvent> = _events.asSharedFlow()

    @Volatile private var currentTarget: Target? = null
    @Volatile private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var renewJob: Job? = null

    private val activeSubscriptions = ConcurrentHashMap<GenaService, ActiveSubscription>()
    /**
     * Tracks SIDs that delivered an initial `SEQ: 0` NOTIFY a few milliseconds
     * before our HTTP client finished reading the `SUBSCRIBE` `200 OK` response
     * (a known UPnP speaker race).
     */
    private val pendingConfirmedSids = ConcurrentHashMap.newKeySet<String>()
    private val confirmedEvents = AtomicBoolean(false)

    /** True only when at least one subscription is active AND a matching NOTIFY arrived. */
    val isReceivingEvents: Boolean
        get() = confirmedEvents.get() && activeSubscriptions.isNotEmpty()

    /** Ephemeral local TCP port currently listening for GENA callbacks, or 0 if stopped. */
    internal val boundCallbackPort: Int
        get() = serverSocket?.localPort ?: 0

    /**
     * Ensures GENA subscriptions are active for `(speakerIp, speakerPort)` using
     * `localIp` as the callback host. Idempotent when already subscribed to the
     * same target with live subscriptions; cleanly unsubscribes and re-subscribes
     * when the target speaker or local Wi-Fi IP changes.
     */
    suspend fun syncTarget(speakerIp: String, speakerPort: Int, localIp: String): Boolean =
        lifecycleMutex.withLock {
            val desired = Target(speakerIp, speakerPort, localIp)
            if (currentTarget == desired &&
                serverSocket?.isClosed == false &&
                activeSubscriptions.isNotEmpty()
            ) {
                return@withLock true
            }

            stopLocked()

            val socket = openCallbackServer(localIp) ?: return@withLock false
            serverSocket = socket
            currentTarget = desired
            val callbackPort = socket.localPort

            acceptJob = scope.launch { acceptLoop(socket) }

            val results = coroutineScope {
                services.map { service ->
                    async(Dispatchers.IO) {
                        subscribeService(desired, callbackPort, service)?.also { sub ->
                            if (currentTarget == desired) {
                                activeSubscriptions[sub.service] = sub
                                if (pendingConfirmedSids.remove(sub.sid)) {
                                    confirmedEvents.set(true)
                                }
                            }
                        }
                    }
                }.awaitAll()
            }

            val subscribed = results.filterNotNull()
            if (subscribed.isEmpty()) {
                Log.d(TAG, "GENA subscribe failed on $speakerIp:$speakerPort; keeping standard polling")
                stopLocked()
                return@withLock false
            }

            Log.d(
                TAG,
                "GENA subscribed to ${subscribed.size} service(s) on $speakerIp:$speakerPort " +
                    "(callback $localIp:$callbackPort)"
            )
            renewJob = scope.launch { renewalLoop(desired, callbackPort) }
            true
        }

    /** Unsubscribes from all active services and closes the callback listener. */
    suspend fun stop() = lifecycleMutex.withLock {
        stopLocked()
    }

    /** Non-blocking teardown safe to call from Android lifecycle callbacks like `Service.onDestroy()`. */
    fun stopAsync() {
        scope.launch { stop() }
    }

    private suspend fun stopLocked() {
        val target = currentTarget
        val toUnsubscribe = activeSubscriptions.values.toList()
        currentTarget = null
        activeSubscriptions.clear()
        pendingConfirmedSids.clear()
        confirmedEvents.set(false)

        renewJob?.cancel()
        renewJob = null
        acceptJob?.cancel()
        acceptJob = null

        runCatching { serverSocket?.close() }
        serverSocket = null

        if (target != null && toUnsubscribe.isNotEmpty()) {
            withContext(NonCancellable + Dispatchers.IO) {
                withTimeoutOrNull(UNSUBSCRIBE_TIMEOUT_MS) {
                    coroutineScope {
                        toUnsubscribe.map { sub ->
                            async { unsubscribeService(target, sub) }
                        }.awaitAll()
                    }
                }
            }
        }
    }

    private fun openCallbackServer(localIp: String): ServerSocket? {
        return try {
            ServerSocket().apply {
                reuseAddress = true
                try {
                    bind(InetSocketAddress(InetAddress.getByName(localIp), 0), 16)
                } catch (_: Exception) {
                    bind(InetSocketAddress(0), 16)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to open GENA callback server socket", e)
            null
        }
    }

    private suspend fun subscribeService(
        target: Target,
        callbackPort: Int,
        service: GenaService
    ): ActiveSubscription? {
        val url = "http://${target.speakerIp}:${target.speakerPort}${service.eventSubPath}"
        val callbackHeader = "<http://${target.localIp}:$callbackPort/event/${service.callbackKey}>"
        val request = Request.Builder()
            .url(url)
            .method("SUBSCRIBE", null)
            .header("CALLBACK", callbackHeader)
            .header("NT", "upnp:event")
            .header("TIMEOUT", "Second-$requestedTimeoutSeconds")
            .build()

        return try {
            httpClient.newCall(request).awaitResponse().use { response ->
                if (!response.isSuccessful) {
                    Log.d(TAG, "SUBSCRIBE ${service.eventSubPath} returned HTTP ${response.code}")
                    return null
                }
                val sid = response.header("SID")?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                val timeout = parseTimeoutSeconds(response.header("TIMEOUT"), requestedTimeoutSeconds)
                ActiveSubscription(service = service, sid = sid, timeoutSeconds = timeout)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "SUBSCRIBE ${service.eventSubPath} failed: ${e.message}")
            null
        }
    }

    private suspend fun renewService(target: Target, sub: ActiveSubscription): ActiveSubscription? {
        val url = "http://${target.speakerIp}:${target.speakerPort}${sub.service.eventSubPath}"
        val request = Request.Builder()
            .url(url)
            .method("SUBSCRIBE", null)
            .header("SID", sub.sid)
            .header("TIMEOUT", "Second-$requestedTimeoutSeconds")
            .build()

        return try {
            httpClient.newCall(request).awaitResponse().use { response ->
                if (!response.isSuccessful) {
                    Log.d(TAG, "Renew ${sub.service.eventSubPath} returned HTTP ${response.code}")
                    return null
                }
                val sid = response.header("SID")?.trim()?.takeIf { it.isNotEmpty() } ?: sub.sid
                val timeout = parseTimeoutSeconds(response.header("TIMEOUT"), sub.timeoutSeconds)
                sub.copy(sid = sid, timeoutSeconds = timeout)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "Renew ${sub.service.eventSubPath} failed: ${e.message}")
            null
        }
    }

    private suspend fun unsubscribeService(target: Target, sub: ActiveSubscription) {
        val url = "http://${target.speakerIp}:${target.speakerPort}${sub.service.eventSubPath}"
        val request = Request.Builder()
            .url(url)
            .method("UNSUBSCRIBE", null)
            .header("SID", sub.sid)
            .build()

        try {
            httpClient.newCall(request).awaitResponse().close()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Best-effort cleanup; ignore unreachable speaker on teardown.
        }
    }

    private suspend fun renewalLoop(target: Target, callbackPort: Int) {
        while (scope.isActive && currentTarget == target) {
            val minTimeoutSec = activeSubscriptions.values.minOfOrNull { it.timeoutSeconds }
                ?: requestedTimeoutSeconds
            val waitMs = maxOf(minRenewIntervalMs, (minTimeoutSec * 600L))
            delay(waitMs)
            if (currentTarget != target) return

            val currentSubs = activeSubscriptions.values.toList()
            for (sub in currentSubs) {
                val renewed = renewService(target, sub)
                    ?: subscribeService(target, callbackPort, sub.service)
                if (renewed != null) {
                    activeSubscriptions[sub.service] = renewed
                } else {
                    activeSubscriptions.remove(sub.service)
                }
            }
            if (activeSubscriptions.isEmpty()) {
                confirmedEvents.set(false)
                Log.w(TAG, "All GENA subscriptions expired/failed on ${target.speakerIp}; falling back to polling")
                return
            }
        }
    }

    private suspend fun acceptLoop(server: ServerSocket) {
        while (scope.isActive && !server.isClosed) {
            val client = try {
                server.accept()
            } catch (_: Exception) {
                if (server.isClosed) return
                continue
            }
            scope.launch(Dispatchers.IO) {
                handleNotifySocket(client)
            }
        }
    }

    private fun handleNotifySocket(socket: Socket) {
        try {
            socket.use { client ->
                client.soTimeout = SOCKET_READ_TIMEOUT_MS
                val input = BufferedInputStream(client.getInputStream())
                val headerBytes = readUntilHeaderEnd(input) ?: return
                val headerText = String(headerBytes, StandardCharsets.ISO_8859_1)
                val lines = headerText.split("\r\n")
                val requestLine = lines.firstOrNull().orEmpty()
                val parts = requestLine.split(' ')
                if (parts.size < 2 || !parts[0].equals("NOTIFY", ignoreCase = true)) {
                    writeOkResponse(client)
                    return
                }
                val path = parts[1]
                val headers = HashMap<String, String>(lines.size)
                for (i in 1 until lines.size) {
                    val line = lines[i]
                    val colon = line.indexOf(':')
                    if (colon > 0) {
                        val key = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                        val value = line.substring(colon + 1).trim()
                        headers[key] = value
                    }
                }

                val body = readBody(input, headers)
                // Respond 200 OK promptly so the speaker never delays subsequent events.
                writeOkResponse(client)

                val sid = headers["sid"] ?: return
                val seq = headers["seq"]?.toLongOrNull() ?: -1L
                val matchingSub = activeSubscriptions.values.firstOrNull { it.sid == sid }
                if (matchingSub == null) {
                    // Speakers often fire SEQ: 0 concurrently with SUBSCRIBE 200 OK.
                    if (seq == 0L && currentTarget != null && GenaService.fromCallbackPath(path) != null) {
                        pendingConfirmedSids.add(sid)
                    }
                    return
                }
                val service = GenaService.fromCallbackPath(path) ?: matchingSub.service

                confirmedEvents.set(true)
                _events.tryEmit(GenaEvent(service = service, sid = sid, seq = seq, body = body))
            }
        } catch (_: Exception) {
            // Malformed/aborted LAN TCP connection — safely ignored.
        }
    }

    private fun writeOkResponse(socket: Socket) {
        runCatching {
            socket.getOutputStream().apply {
                write(HTTP_200_OK)
                flush()
            }
        }
    }

    private fun readUntilHeaderEnd(input: BufferedInputStream): ByteArray? {
        val out = ByteArrayOutputStream(512)
        var state = 0
        while (out.size() < MAX_HEADER_BYTES) {
            val b = input.read()
            if (b < 0) return null
            out.write(b)
            state = when {
                state == 0 && b == '\r'.code -> 1
                state == 1 && b == '\n'.code -> 2
                state == 2 && b == '\r'.code -> 3
                state == 3 && b == '\n'.code -> return out.toByteArray()
                b == '\r'.code -> 1
                else -> 0
            }
        }
        return null
    }

    private fun readBody(input: BufferedInputStream, headers: Map<String, String>): String {
        val contentLength = headers["content-length"]?.toIntOrNull()
        if (contentLength != null && contentLength > 0) {
            val toRead = contentLength.coerceAtMost(MAX_BODY_BYTES)
            val buffer = ByteArray(toRead)
            var offset = 0
            while (offset < toRead) {
                val read = input.read(buffer, offset, toRead - offset)
                if (read <= 0) break
                offset += read
            }
            return String(buffer, 0, offset, StandardCharsets.UTF_8)
        }
        if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
            return readChunkedBody(input)
        }
        return ""
    }

    private fun readChunkedBody(input: BufferedInputStream): String {
        val out = ByteArrayOutputStream(1024)
        while (out.size() < MAX_BODY_BYTES) {
            val sizeLine = readLineAscii(input) ?: break
            val chunkSize = sizeLine.substringBefore(';').trim().toIntOrNull(16) ?: break
            if (chunkSize <= 0) break
            var remaining = chunkSize
            val buf = ByteArray(minOf(chunkSize, 4096))
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(remaining, buf.size))
                if (n <= 0) return String(out.toByteArray(), StandardCharsets.UTF_8)
                val allowed = minOf(n, MAX_BODY_BYTES - out.size())
                if (allowed > 0) out.write(buf, 0, allowed)
                remaining -= n
            }
            // Consume trailing CRLF after chunk payload
            readLineAscii(input)
        }
        return String(out.toByteArray(), StandardCharsets.UTF_8)
    }

    private fun readLineAscii(input: BufferedInputStream): String? {
        val sb = StringBuilder(32)
        while (sb.length < 1024) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) break
            if (b != '\r'.code) sb.append(b.toChar())
        }
        return sb.toString()
    }
}
