package dev.homeshield.app.diagnostics

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeResultTest {
    @Test
    fun `guard passes a normal result through`() {
        val expected = ProbeResult("a", "A", ProbeStatus.WORKS, "fine")
        assertEquals(expected, guard("a", "A") { expected })
    }

    @Test
    fun `guard reports a SecurityException as blocked`() {
        val result = guard("a", "A") { throw SecurityException("not allowed") }
        assertEquals(ProbeStatus.BLOCKED, result.status)
        assertEquals("a", result.id)
        assertEquals("SecurityException: not allowed", result.facts["exception"])
    }

    @Test
    fun `guard reports any other exception as an error`() {
        val result = guard("a", "A") { throw IllegalStateException("boom") }
        assertEquals(ProbeStatus.ERROR, result.status)
        assertEquals("IllegalStateException: boom", result.facts["exception"])
    }

    @Test
    fun `describe handles a missing message and trims a long one`() {
        assertEquals("IllegalStateException", describe(IllegalStateException()))
        val long = describe(RuntimeException("x".repeat(500)))
        assertEquals("RuntimeException: ".length + 200, long.length)
    }

    @Test
    fun `a failed connection is described without any address`() {
        // The message Android produced on a Pixel 8 Pro, with documentation addresses substituted.
        val timeout = java.net.SocketTimeoutException(
            "failed to connect to /10.8.0.1 (port 53) from /192.0.2.44 (port 39652) after 3000ms",
        )
        assertEquals("SocketTimeoutException: timed out", describeConnectFailure(timeout))
        assertEquals(
            "ConnectException: ECONNREFUSED",
            describeConnectFailure(java.net.ConnectException("failed to connect to /10.8.0.1 (port 53) from /192.0.2.44: connect failed: ECONNREFUSED (Connection refused)")),
        )
        assertEquals(
            "SocketException: EPERM",
            describeConnectFailure(java.net.SocketException("connect failed: EPERM (Operation not permitted)")),
        )
        assertEquals("IllegalStateException", describeConnectFailure(IllegalStateException("from /192.0.2.44")))
    }

    @Test
    fun `attempt reports value, null and refusal distinctly`() {
        assertEquals("1", attempt { 1 })
        assertEquals("null", attempt { null })
        assertEquals("!SecurityException: no", attempt { throw SecurityException("no") })
    }

    @Test
    fun `exported report never contains on-device-only lines`() {
        val report = DiagnosticsReport(
            generatedAtEpochSeconds = 1_798_000_000,
            appVersion = "0.0.1",
            results = listOf(
                ProbeResult(
                    id = "app_ops",
                    title = "Special access",
                    status = ProbeStatus.WORKS,
                    summary = "Readable",
                    facts = mapOf("overlay.requesting" to "12"),
                    onDeviceOnly = listOf("Display over other apps: com.secret.banking, com.private.app"),
                ),
            ),
        )
        val json = report.toJson()

        assertFalse("app names must not be exported", json.contains("com.secret.banking"))
        assertFalse(json.contains("com.private.app"))
        assertFalse(json.contains("onDeviceOnly"))

        val root = Json.parseToJsonElement(json).jsonObject
        assertEquals("1", root["schema"]!!.jsonPrimitive.content)
        assertEquals("0.0.1", root["appVersion"]!!.jsonPrimitive.content)
        val first = root["results"]!!.jsonArray[0].jsonObject
        assertEquals("WORKS", first["status"]!!.jsonPrimitive.content)
        assertEquals("12", first["facts"]!!.jsonObject["overlay.requesting"]!!.jsonPrimitive.content)
        assertTrue(first.keys.containsAll(listOf("id", "title", "status", "summary", "facts")))
    }

    @Test
    fun `finished log line carries ids and statuses and nothing else`() {
        val line = finishedLogLine(
            listOf(
                ProbeResult("build", "Build", ProbeStatus.INFO, "s"),
                ProbeResult("keystore", "Key", ProbeStatus.WORKS, "s", facts = mapOf("k" to "v")),
                ProbeResult("app_ops", "Ops", ProbeStatus.BLOCKED, "s", onDeviceOnly = listOf("com.secret.app")),
                ProbeResult("network", "Net", ProbeStatus.WORKS, "s"),
            ),
        )
        assertEquals(
            "diagnostics finished results=4 works=[keystore,network] blocked=[app_ops] error=[] info=[build]",
            line,
        )
    }
}
