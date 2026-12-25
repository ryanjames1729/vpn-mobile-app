package dev.homeshield.app.checkin

import dev.homeshield.app.audit.AccessKind
import dev.homeshield.app.audit.FakeInstalledApps
import dev.homeshield.app.audit.FakeInstalledApps.Companion.adb
import dev.homeshield.app.audit.FakeInstalledApps.Companion.allowed
import dev.homeshield.app.audit.FakeInstalledApps.Companion.defaultGranted
import dev.homeshield.app.audit.FakeInstalledApps.Companion.play
import dev.homeshield.app.audit.FakeInstalledApps.Companion.refusedOp
import dev.homeshield.app.audit.FakeInstalledApps.Companion.system
import dev.homeshield.app.audit.audit
import dev.homeshield.app.device.Read
import dev.homeshield.app.posture.FakePhoneState
import dev.homeshield.app.posture.PostureRunner
import dev.homeshield.app.posture.VpnState
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReportTest {
    /** A phone with a few things wrong, so every part of the report has something in it. */
    private fun phone() = FakePhoneState().apply {
        global["adb_enabled"] = Read.Ok("1")
        global["development_settings_enabled"] = Read.Ok("1")
        secure["always_on_vpn_lockdown"] = Read.Ok(null)
    }

    private fun apps() = FakeInstalledApps(
        apps = Read.Ok(
            listOf(
                play("plain"),
                play("drawer", mapOf(AccessKind.OVERLAY to allowed(), AccessKind.ALL_FILES to allowed())),
                play("asker", mapOf(AccessKind.USAGE_ACCESS to refusedOp())),
                system("quiet"),
                system("dialer", mapOf(AccessKind.OVERLAY to defaultGranted())),
                adb("tool"),
            ),
        ),
        accessibilityApi = Read.Ok(setOf("com.example.drawer")),
    )

    private fun example() = buildReport(PostureRunner.run(phone()), audit(apps()), "0.3.0", 37, "2026-12-05", 1_798_000_000)

    private fun keysOf(element: JsonElement, path: String = ""): Set<String> = when (element) {
        is JsonObject -> element.flatMap { (key, value) -> setOf("$path$key") + keysOf(value, "$path$key.") }.toSet()
        is JsonArray -> element.flatMap { keysOf(it, path) }.toSet()
        else -> emptySet()
    }

    @Test
    fun `the report is exactly the example the server's tests also read`() {
        // server/api/internal/httpapi/report_example_test.go feeds this same file to the
        // server's validator. If the app's output changes, both sides see it.
        val file = File("../../testdata/report-example.json")
        val built = example().toBytes().toString(Charsets.UTF_8) + "\n"
        if (System.getenv("HS_UPDATE_FIXTURES") == "1") file.writeText(built)
        assertEquals(file.readText(), built)
    }

    @Test
    fun `nothing is sent beyond the fields the architecture document lists`() {
        val json = Json.parseToJsonElement(example().toBytes().toString(Charsets.UTF_8))
        assertEquals(
            setOf(
                "schema", "sent_at", "app_version",
                "android", "android.sdk", "android.security_patch",
                "posture", "posture.score", "posture.items", "posture.items.id", "posture.items.state", "posture.items.severity",
                "apps", "apps.total", "apps.risky", "apps.risky.package", "apps.risky.access", "apps.risky.access_basis", "apps.risky.source",
            ),
            keysOf(json),
        )
    }

    @Test
    fun `the 13 scored items are sent by ID with their state and severity, and no sentences`() {
        val report = example()
        assertEquals(PostureRunner.checks.map { it.id }, report.posture.items.map { it.id })
        val byId = report.posture.items.associateBy { it.id }
        assertEquals(Report.Item("usb_debugging", "fail", "high"), byId["usb_debugging"])
        assertEquals(Report.Item("vpn_lockdown", "unknown", "high"), byId["vpn_lockdown"])
        assertEquals(Report.Item("lock_screen_set", "pass", "critical"), byId["lock_screen_set"])
        val text = report.toBytes().toString(Charsets.UTF_8)
        assertFalse("a screen sentence leaked into the report", "debugging is" in text.lowercase() || "Settings" in text)
    }

    @Test
    fun `only apps with access or from outside play are named, the rest are counted`() {
        val apps = example().apps
        assertEquals(6, apps.total)
        assertEquals(
            listOf(
                Report.Risky("com.android.dialer", listOf("overlay"), "granted", "preinstalled"),
                Report.Risky("com.example.asker", listOf("usage_access"), "requested", "play"),
                Report.Risky("com.example.drawer", listOf("accessibility", "all_files", "overlay"), "granted", "play"),
                Report.Risky("org.side.tool", emptyList(), null, "adb"),
            ),
            apps.risky,
        )
        // An app with no access has no basis field at all, which is what the server expects.
        val tool = Json.parseToJsonElement(example().toBytes().toString(Charsets.UTF_8))
            .jsonObject.getValue("apps").jsonObject.getValue("risky").jsonArray.last().jsonObject
        assertEquals(setOf("package", "access", "source"), tool.keys)
    }

    @Test
    fun `the score sent is the one on screen, capped when a critical item fails`() {
        assertEquals(PostureRunner.run(phone()).score.value, example().posture.score)
        val noVpn = phone().apply { vpn = Read.Ok(VpnState.NOT_VPN) }
        val posture = PostureRunner.run(noVpn)
        assertTrue(posture.score.capped)
        assertEquals(49, buildReport(posture, null, "0.3.0", 37, "2026-12-05", 1).posture.score)
    }

    @Test
    fun `a phone on which nothing can be read sends a score of zero, never a good one`() {
        val posture = PostureRunner.run(FakePhoneState.refusingEverything())
        val report = buildReport(posture, null, "0.3.0", 37, null, 1)
        assertEquals(0, report.posture.score)
        assertTrue(report.posture.items.all { it.state == "unknown" })
        assertEquals("unknown", report.android.securityPatch)
        assertEquals(Report.Apps(0, emptyList()), report.apps)
    }

    @Test
    fun `values the server would refuse are replaced, not sent`() {
        val posture = PostureRunner.run(phone())
        assertEquals("unknown", buildReport(posture, null, "1.0 beta!", 37, "2026-12-05", 1).appVersion)
        assertEquals("unknown", buildReport(posture, null, "", 37, "2026-12-05", 1).appVersion)
        assertEquals("0.0.0-dev", buildReport(posture, null, "0.0.0-dev", 37, "2026-12-05", 1).appVersion)
        assertEquals("unknown", buildReport(posture, null, "0.3.0", 37, "December 2026", 1).android.securityPatch)
    }

    @Test
    fun `the report is plain JSON in the order of the architecture document`() {
        val json = Json.parseToJsonElement(example().toBytes().toString(Charsets.UTF_8)).jsonObject
        assertEquals(listOf("schema", "sent_at", "app_version", "android", "posture", "apps"), json.keys.toList())
        assertEquals(1, json.getValue("schema").jsonPrimitive.int)
        assertEquals(1_798_000_000, json.getValue("sent_at").jsonPrimitive.int)
    }

    @Test
    fun `the change digest ignores the time and version and follows what the server acts on`() {
        val posture = PostureRunner.run(phone())
        val snapshot = audit(apps())
        val base = buildReport(posture, snapshot, "0.3.0", 37, "2026-12-05", 1_000)
        assertEquals(base.changeDigest(), buildReport(posture, snapshot, "0.3.1", 38, "2027-01-05", 2_000).changeDigest())

        val fixed = PostureRunner.run(phone().apply { global["adb_enabled"] = Read.Ok("0") })
        assertNotEquals(base.changeDigest(), buildReport(fixed, snapshot, "0.3.0", 37, "2026-12-05", 1_000).changeDigest())

        val oneMore = audit(FakeInstalledApps(apps = Read.Ok((apps().apps as Read.Ok).value + adb("second"))))
        assertNotEquals(base.changeDigest(), buildReport(posture, oneMore, "0.3.0", 37, "2026-12-05", 1_000).changeDigest())

        val newAccess = audit(apps().apply { notificationListeners = Read.Ok(setOf("com.example.drawer")) })
        assertNotEquals(base.changeDigest(), buildReport(posture, newAccess, "0.3.0", 37, "2026-12-05", 1_000).changeDigest())

        // One more ordinary Play app tells the server nothing it acts on.
        val plain = audit(FakeInstalledApps(apps = Read.Ok((apps().apps as Read.Ok).value + play("another")), accessibilityApi = Read.Ok(setOf("com.example.drawer"))))
        assertEquals(base.changeDigest(), buildReport(posture, plain, "0.3.0", 37, "2026-12-05", 1_000).changeDigest())
    }

    @Test
    fun `the change digest follows the score and each state by itself, and not the order things are listed in`() {
        val base = example()
        val items = base.posture.items
        assertNotEquals(base.changeDigest(), base.copy(posture = base.posture.copy(score = base.posture.score - 1)).changeDigest())
        val oneState = items.mapIndexed { i, item -> if (i == 0) item.copy(state = if (item.state == "pass") "fail" else "pass") else item }
        assertNotEquals(base.changeDigest(), base.copy(posture = base.posture.copy(items = oneState)).changeDigest())

        assertTrue(items.size > 1 && base.apps.risky.size > 1)
        val shuffled = base.copy(
            posture = base.posture.copy(items = items.reversed()),
            apps = base.apps.copy(risky = base.apps.risky.reversed().map { it.copy(access = it.access.reversed()) }),
        )
        assertEquals(base.changeDigest(), shuffled.changeDigest())
    }

    @Test
    fun `no more apps are named than the server keeps`() {
        val many = audit(FakeInstalledApps(apps = Read.Ok((1..MAX_RISKY_APPS + 5).map { adb("tool$it") })))
        val report = buildReport(PostureRunner.run(phone()), many, "0.3.0", 37, "2026-12-05", 1_000)
        assertEquals(MAX_RISKY_APPS, report.apps.risky.size)
        assertEquals(MAX_RISKY_APPS + 5, report.apps.total)
    }
}
