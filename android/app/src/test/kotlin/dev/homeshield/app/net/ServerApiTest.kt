package dev.homeshield.app.net

import dev.homeshield.app.enroll.decodeBase64Url
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.ConnectException
import javax.net.ssl.SSLHandshakeException

class ServerApiTest {
    private val device = "5d2b6c1e0f9a48d3b7c4e1a2f3b4c5d6"
    private val key = SoftwareKey()
    private val now = 1_798_000_000L

    private class Sent(val url: String, val headers: Map<String, String>, val body: ByteArray)

    private val sent = mutableListOf<Sent>()

    private fun api(answer: () -> HttpReply): ServerApi {
        val transport = Transport { url, headers, body ->
            sent += Sent(url, headers, body)
            answer()
        }
        return ServerApi(transport, RequestSigner(key::sign, { now }), "https://10.8.0.1:8443", { now })
    }

    private fun reply(status: Int, body: String) = HttpReply(status, body.toByteArray())
    private fun read(status: Int, body: String) = ServerApi.read(reply(status, body), now)

    @Test
    fun `an accepted check-in gives the server's time and interval`() {
        assertEquals(
            CallOutcome.Accepted(1_798_000_003, 3600, null),
            read(200, """{"server_time":1798000003,"interval_seconds":3600,"commands":[]}"""),
        )
    }

    @Test
    fun `an accepted enrollment gives the device ID`() {
        assertEquals(
            CallOutcome.Accepted(1_798_000_003, 900, device),
            read(200, """{"device_id":"$device","server_time":1798000003,"interval_seconds":900}"""),
        )
    }

    @Test
    fun `a 200 that is not the expected answer is not taken as success`() {
        for (body in listOf("", "ok", "[]", "{}", """{"server_time":1}""", """{"interval_seconds":60}""",
            """{"server_time":1,"interval_seconds":0}""", """{"server_time":1,"interval_seconds":-5}""",
            """{"server_time":"soon","interval_seconds":60}""",
            """{"device_id":"NOT-AN-ID","server_time":1,"interval_seconds":60}""",
            """{"device_id":"${device.uppercase()}","server_time":1,"interval_seconds":60}""")) {
            assertEquals(body, CallOutcome.BadAnswer, read(200, body))
        }
    }

    @Test
    fun `a refusal says nothing unless it carries the server's time`() {
        assertEquals(CallOutcome.Refused, read(401, """{"error":"unauthorized"}"""))
        assertEquals(CallOutcome.Refused, read(401, "garbage"))
        assertEquals(CallOutcome.ClockSkew(1_798_009_999, now), read(401, """{"error":"unauthorized","server_time":1798009999}"""))
    }

    @Test
    fun `other answers are told apart`() {
        assertEquals(CallOutcome.Rejected("posture.score must be between 0 and 100"), read(400, """{"error":"posture.score must be between 0 and 100"}"""))
        assertEquals(CallOutcome.Rejected("request body rejected"), read(413, """{"error":"request body rejected"}"""))
        assertEquals(CallOutcome.Rejected("no reason given"), read(400, "<html>"))
        assertEquals(CallOutcome.TooMany, read(429, """{"error":"too many requests"}"""))
        assertEquals(CallOutcome.ServerError(500), read(500, """{"error":"server error"}"""))
        assertEquals(CallOutcome.ServerError(404), read(404, ""))
        assertEquals(CallOutcome.ServerError(302), read(302, ""))
    }

    @Test
    fun `the server's words are cut short and stripped before they are shown`() {
        val outcome = read(400, """{"error":"line one\nline two\u202e ${"x".repeat(500)}"}""") as CallOutcome.Rejected
        assertEquals(ServerApi.MAX_MESSAGE_LENGTH, outcome.message.length)
        assertTrue(outcome.message.startsWith("line oneline two x"))
    }

    @Test
    fun `a check-in is posted signed to the check-in path with the report as its body`() {
        val report = """{"schema":1}""".toByteArray()
        val outcome = api { reply(200, """{"server_time":$now,"interval_seconds":3600,"commands":[]}""") }.checkIn(device, report)

        assertEquals(CallOutcome.Accepted(now, 3600, null), outcome)
        val request = sent.single()
        assertEquals("https://10.8.0.1:8443/v1/checkin", request.url)
        assertArrayEquals(report, request.body)
        assertEquals(device, request.headers[Hs1.HEADER_DEVICE])
        assertTrue(HeaderRules.valid(request.headers.mapValues { listOf(it.value) }, requireDevice = true))
        val canonical = Hs1.canonical(
            "POST", "/v1/checkin", request.headers.getValue(Hs1.HEADER_TIMESTAMP), request.headers.getValue(Hs1.HEADER_NONCE), device, report,
        )
        assertTrue(verifies(key.pair.public, canonical, decodeBase64Url(request.headers.getValue(Hs1.HEADER_SIGNATURE))!!))
    }

    @Test
    fun `enrollment sends the code, the public key and the attestation, signed by the new key`() {
        val token = "t".repeat(43)
        val outcome = api { reply(200, """{"device_id":"$device","server_time":$now,"interval_seconds":3600}""") }.enroll(token, key)

        assertEquals(CallOutcome.Accepted(now, 3600, device), outcome)
        val request = sent.single()
        assertEquals("https://10.8.0.1:8443/v1/enroll", request.url)
        assertNull(request.headers[Hs1.HEADER_DEVICE])
        assertTrue(HeaderRules.valid(request.headers.mapValues { listOf(it.value) }, requireDevice = false))

        val body = Json.parseToJsonElement(request.body.toString(Charsets.UTF_8)).jsonObject
        // Exactly the three fields the server reads. The device's name is not sent.
        assertEquals(setOf("token", "public_key", "attestation"), body.keys)
        assertEquals(token, body.getValue("token").jsonPrimitive.content)
        assertArrayEquals(key.publicKeyDer(), decodeBase64Url(body.getValue("public_key").jsonPrimitive.content))
        assertEquals(listOf("AQID", "BAU"), body.getValue("attestation").jsonArray.map { it.jsonPrimitive.content })

        val canonical = Hs1.canonical(
            "POST", "/v1/enroll", request.headers.getValue(Hs1.HEADER_TIMESTAMP), request.headers.getValue(Hs1.HEADER_NONCE), "", request.body,
        )
        assertTrue(verifies(key.pair.public, canonical, decodeBase64Url(request.headers.getValue(Hs1.HEADER_SIGNATURE))!!))
    }

    @Test
    fun `an enrollment answer without a device ID is not an enrollment`() {
        val outcome = api { reply(200, """{"server_time":$now,"interval_seconds":3600}""") }.enroll("t".repeat(43), key)
        assertEquals(CallOutcome.BadAnswer, outcome)
    }

    @Test
    fun `a wrong certificate and no answer are told apart`() {
        val wrongServer = api { throw SSLHandshakeException("handshake failed").apply { initCause(PinMismatchException()) } }
        assertEquals(CallOutcome.PinMismatch, wrongServer.checkIn(device, ByteArray(0)))

        val noTunnel = api { throw ConnectException("failed to connect to /10.8.0.1 (port 8443)") }
        // Only the kind of error is kept: its message holds the server's address.
        assertEquals(CallOutcome.Unreachable("ConnectException"), noTunnel.checkIn(device, ByteArray(0)))

        val otherTls = api { throw SSLHandshakeException("protocol version") }
        assertEquals(CallOutcome.Unreachable("SSLHandshakeException"), otherTls.checkIn(device, ByteArray(0)))
        assertEquals(CallOutcome.Unreachable("IOException"), api { throw IOException("x") }.enroll("t".repeat(43), key))
    }
}
