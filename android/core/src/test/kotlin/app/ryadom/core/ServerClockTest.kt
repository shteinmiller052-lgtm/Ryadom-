package app.ryadom.core

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

class ServerClockTest {
    private val asked = mutableListOf<Long>()
    /** Как gate: отказывает, если время в подписи дальше пяти минут от его часов. */
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/") { x ->
            val time = Json.parseToJsonElement(x.requestBody.readBytes().decodeToString()).jsonObject["timestamp"]!!.jsonPrimitive.long
            asked += time
            val isFine = abs(System.currentTimeMillis() / 1000 - time) <= 300 && "strange" !in x.requestURI.path
            val text = if (isFine) """{"status":"approved"}""" else """{"error":"bad_request","message":"проверьте дату и время на телефоне"}"""
            x.sendResponseHeaders(if (isFine) 200 else 400, 0)
            x.responseBody.use { it.write(text.toByteArray()) }
        }
        start()
    }
    private val gate = GateClient("http://127.0.0.1:${server.address.port}")
    private val key = DeviceKey.generate()

    @AfterTest fun end() { server.stop(0); ServerClock.device = System::currentTimeMillis; ServerClock.learn(System.currentTimeMillis()) }

    @Test fun wrongClockDoesNotStopEntry() = runBlocking {
        for (hours in listOf(-3, 5, 24 * 400)) {
            ServerClock.device = { System.currentTimeMillis() + hours * 3_600_000L }
            asked.clear()
            assertEquals("approved", gate.claimStatus("a", key))
            assertEquals("approved", gate.claimStatus("a", key))
            assertEquals(3, asked.size, "ошибается только первый раз")
            assertTrue(abs(CallSignal("c", "D", CallSignal.Body.Hangup).sentAt - System.currentTimeMillis()) < 5_000)
        }
        // Часы поправили: поправка уходит со следующим ответом.
        ServerClock.device = System::currentTimeMillis
        assertEquals("approved", gate.claimStatus("a", key))
        assertTrue(abs(ServerClock.now() - System.currentTimeMillis()) < 1_000)
    }

    @Test fun farDateIsNamed() {
        assertTrue("дату" in NoConnection(javax.net.ssl.SSLHandshakeException("x").apply { initCause(java.security.cert.CertificateException(java.security.cert.CertificateNotYetValidException())) }).message!!)
        assertTrue("интернет" in NoConnection(java.io.IOException()).message!!)
    }

    @Test fun otherRefusalsAreNotRepeated() = runBlocking {
        assertFailsWith<GateError> { gate.claimStatus("strange", key) }
        assertEquals(1, asked.size)
    }
}
