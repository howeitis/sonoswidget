package com.sycamorecreek.sonoswidget.sonos.local

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

class SonosGenaSubscriberTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `subscribes, confirms events only after matching SID NOTIFY, parses chunked body, and unsubscribes on stop`() = runBlocking {
        val methods = CopyOnWriteArrayList<String>()
        val unsubscribeSids = CopyOnWriteArrayList<String>()
        val callbackHeaders = CopyOnWriteArrayList<String>()

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                methods += "${request.method} ${request.path}"
                return when (request.method) {
                    "SUBSCRIBE" -> {
                        request.getHeader("CALLBACK")?.let { callbackHeaders += it }
                        MockResponse()
                            .setResponseCode(200)
                            .addHeader("SID", "uuid:RINCON_TEST_001")
                            .addHeader("TIMEOUT", "Second-1800")
                    }
                    "UNSUBSCRIBE" -> {
                        request.getHeader("SID")?.let { unsubscribeSids += it }
                        MockResponse().setResponseCode(200)
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val subscriber = SonosGenaSubscriber(
            services = listOf(SonosGenaSubscriber.GenaService.AV_TRANSPORT)
        )
        try {
            assertTrue(subscriber.syncTarget("127.0.0.1", server.port, "127.0.0.1"))
            val callbackPort = subscriber.boundCallbackPort
            assertTrue("Expected bound ephemeral callback port", callbackPort > 0)
            assertEquals(
                listOf("<http://127.0.0.1:$callbackPort/event/avtransport>"),
                callbackHeaders
            )

            // Before any NOTIFY arrives, isReceivingEvents must stay false (firewall safety).
            assertFalse(subscriber.isReceivingEvents)

            // Spoofed SID must be ignored and must not confirm the subscription.
            val spoofStatus = sendRawNotify(
                port = callbackPort,
                path = "/event/avtransport",
                sid = "uuid:WRONG_SID",
                seq = 0,
                body = "<e:propertyset/>"
            )
            assertTrue(spoofStatus.startsWith("HTTP/1.1 200"))
            assertFalse(subscriber.isReceivingEvents)

            // Initial SEQ: 0 NOTIFY from the speaker confirms delivery.
            val seq0Deferred = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(2_000L) { subscriber.events.first() }
            }
            val seq0Status = sendRawNotify(
                port = callbackPort,
                path = "/event/avtransport",
                sid = "uuid:RINCON_TEST_001",
                seq = 0,
                body = "<e:propertyset><e:property><LastChange/></e:property></e:propertyset>"
            )
            assertTrue(seq0Status.startsWith("HTTP/1.1 200"))
            val seq0Event = seq0Deferred.await()
            assertEquals(0L, seq0Event.seq)
            assertEquals(SonosGenaSubscriber.GenaService.AV_TRANSPORT, seq0Event.service)
            assertTrue(subscriber.isReceivingEvents)

            // Subsequent chunked SEQ: 1 NOTIFY delivers body cleanly.
            val seq1Deferred = async(start = CoroutineStart.UNDISPATCHED) {
                withTimeout(2_000L) { subscriber.events.first { it.seq == 1L } }
            }
            val chunkBody = "<e:propertyset><e:property>PLAYING</e:property></e:propertyset>"
            val seq1Status = sendChunkedNotify(
                port = callbackPort,
                path = "/event/avtransport",
                sid = "uuid:RINCON_TEST_001",
                seq = 1,
                body = chunkBody
            )
            assertTrue(seq1Status.startsWith("HTTP/1.1 200"))
            val seq1Event = seq1Deferred.await()
            assertEquals(chunkBody, seq1Event.body)
        } finally {
            subscriber.stop()
        }

        assertFalse(subscriber.isReceivingEvents)
        assertEquals(0, subscriber.boundCallbackPort)
        assertEquals(listOf("uuid:RINCON_TEST_001"), unsubscribeSids)
    }

    @Test
    fun `parseTimeoutSeconds handles valid, infinite, out-of-range, and malformed values`() {
        assertEquals(1800, SonosGenaSubscriber.parseTimeoutSeconds("Second-1800"))
        assertEquals(60, SonosGenaSubscriber.parseTimeoutSeconds("Second-10"))
        assertEquals(3600, SonosGenaSubscriber.parseTimeoutSeconds("Second-99999"))
        assertEquals(1800, SonosGenaSubscriber.parseTimeoutSeconds("infinite"))
        assertEquals(1800, SonosGenaSubscriber.parseTimeoutSeconds("garbage"))
    }

    private fun sendRawNotify(port: Int, path: String, sid: String, seq: Long, body: String): String {
        val bodyBytes = body.toByteArray(StandardCharsets.UTF_8)
        val payload = buildString {
            append("NOTIFY $path HTTP/1.1\r\n")
            append("HOST: 127.0.0.1:$port\r\n")
            append("NT: upnp:event\r\n")
            append("NTS: upnp:propchange\r\n")
            append("SID: $sid\r\n")
            append("SEQ: $seq\r\n")
            append("Content-Length: ${bodyBytes.size}\r\n")
            append("\r\n")
            append(body)
        }
        return Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 2_000
            socket.getOutputStream().write(payload.toByteArray(StandardCharsets.UTF_8))
            socket.getOutputStream().flush()
            BufferedReader(InputStreamReader(socket.getInputStream())).readLine().orEmpty()
        }
    }

    private fun sendChunkedNotify(port: Int, path: String, sid: String, seq: Long, body: String): String {
        val hexLen = body.toByteArray(StandardCharsets.UTF_8).size.toString(16)
        val payload = buildString {
            append("NOTIFY $path HTTP/1.1\r\n")
            append("HOST: 127.0.0.1:$port\r\n")
            append("NT: upnp:event\r\n")
            append("NTS: upnp:propchange\r\n")
            append("SID: $sid\r\n")
            append("SEQ: $seq\r\n")
            append("Transfer-Encoding: chunked\r\n")
            append("\r\n")
            append("$hexLen\r\n")
            append("$body\r\n")
            append("0\r\n\r\n")
        }
        return Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 2_000
            socket.getOutputStream().write(payload.toByteArray(StandardCharsets.UTF_8))
            socket.getOutputStream().flush()
            BufferedReader(InputStreamReader(socket.getInputStream())).readLine().orEmpty()
        }
    }
}
