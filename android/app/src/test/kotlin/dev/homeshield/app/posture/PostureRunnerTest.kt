package dev.homeshield.app.posture

import dev.homeshield.app.device.Read
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PostureRunnerTest {
    @Test
    fun `a well set up phone scores 100 with every item passing`() {
        val report = PostureRunner.run(FakePhoneState())
        assertEquals(emptyList<String>(), report.results.filter { it.state != PostureState.PASS }.map { it.id })
        assertEquals(100, report.score.value)
    }

    @Test
    fun `nothing passes on a phone that refuses every read`() {
        val report = PostureRunner.run(FakePhoneState.refusingEverything())
        assertEquals(
            "an item the app cannot read must never be shown as a pass",
            emptyList<String>(),
            report.results.filter { it.state != PostureState.UNKNOWN }.map { it.id },
        )
        assertNull(report.score.value)
    }

    @Test
    fun `each refused read leaves its own item unknown`() {
        // Refuse one read at a time; the items that depend on it, and only those, become unknown.
        val cases: List<Pair<FakePhoneState.() -> Unit, Set<String>>> = listOf(
            Pair({ deviceSecure = FakePhoneState.refused }, setOf("lock_screen_set")),
            Pair({ lockComplexity = FakePhoneState.refused }, setOf("lock_strength")),
            Pair({ vpn = FakePhoneState.refused }, setOf("vpn_active")),
            Pair({ secure["always_on_vpn_lockdown"] = FakePhoneState.refused }, setOf("vpn_lockdown")),
            Pair({ rootIndicators = FakePhoneState.refused }, setOf("root_indicators")),
            Pair({ securityPatch = FakePhoneState.refused }, setOf("patch_age")),
            Pair({ advancedProtection = FakePhoneState.refused }, setOf("advanced_protection", "play_protect")),
            Pair({ global["adb_enabled"] = FakePhoneState.refused }, setOf("usb_debugging")),
            Pair({ global["adb_wifi_enabled"] = FakePhoneState.refused }, setOf("wireless_debugging")),
            Pair({ installRequesters = FakePhoneState.refused }, setOf("unknown_sources")),
            Pair({ global["development_settings_enabled"] = FakePhoneState.refused }, setOf("developer_options")),
            Pair({ global["private_dns_mode"] = FakePhoneState.refused }, setOf("private_dns")),
        )
        val covered = mutableSetOf<String>()
        for ((refuse, expected) in cases) {
            val report = PostureRunner.run(FakePhoneState().apply(refuse))
            val unknown = report.results.filter { it.state == PostureState.UNKNOWN }.map { it.id }.toSet()
            assertEquals(expected, unknown)
            assertEquals(emptyList<String>(), report.results.filter { it.state == PostureState.FAIL }.map { it.id })
            covered += expected
        }
        assertEquals("every check has a case above", PostureRunner.checks.map { it.id }.toSet(), covered)
    }

    @Test
    fun `turning usb debugging on fails that item and lowers the score`() {
        // Acceptance check 7. Developer options must be on for USB debugging to be on.
        val phone = FakePhoneState()
        val before = PostureRunner.run(phone)
        phone.global["development_settings_enabled"] = Read.Ok("1")
        phone.global["adb_enabled"] = Read.Ok("1")
        val after = PostureRunner.run(phone)

        assertEquals(listOf("usb_debugging", "developer_options"), after.results.filter { it.state == PostureState.FAIL }.map { it.id })
        assertEquals(100, before.score.value)
        assertEquals(100 * (204 - 15 - 8) / 204, after.score.value)
        assertNotNull(after.results.single { it.id == "usb_debugging" }.link)
    }

    @Test
    fun `a private dns provider and a dropped vpn each fail their item and lower the score`() {
        // The other two settings named in acceptance check 7.
        val dns = PostureRunner.run(FakePhoneState().apply { global["private_dns_mode"] = Read.Ok("hostname") })
        assertEquals(listOf("private_dns"), dns.results.filter { it.state == PostureState.FAIL }.map { it.id })
        assertEquals(100 * (204 - 8) / 204, dns.score.value)

        val vpn = PostureRunner.run(
            FakePhoneState(vpn = Read.Ok(VpnState.NOT_VPN)).apply { secure["always_on_vpn_lockdown"] = Read.Ok("0") },
        )
        assertEquals(listOf("vpn_active", "vpn_lockdown"), vpn.results.filter { it.state == PostureState.FAIL }.map { it.id })
        assertEquals(CRITICAL_CAP, vpn.score.value)
        assertTrue(vpn.score.capped)
    }

    @Test
    fun `under the cap the uncapped figure still follows each change`() {
        // The owner's phone before the server exists: no VPN, kill switch never set.
        val phone = FakePhoneState(vpn = Read.Ok(VpnState.NOT_VPN)).apply { secure["always_on_vpn_lockdown"] = Read.Ok(null) }
        val before = PostureRunner.run(phone).score
        phone.global["development_settings_enabled"] = Read.Ok("1")
        phone.global["adb_enabled"] = Read.Ok("1")
        val after = PostureRunner.run(phone).score

        assertEquals(CRITICAL_CAP, before.value)
        assertEquals(CRITICAL_CAP, after.value)
        assertEquals(100 * (204 - 25 - 15) / (204 - 15), before.uncapped)
        assertEquals(100 * (204 - 25 - 15 - 15 - 8) / (204 - 15), after.uncapped)
    }

    @Test
    fun `a check that throws is reported as unknown and the rest still run`() {
        val broken = object : PostureCheck {
            override val id = "broken"
            override val title = "Broken"
            override val severity = Severity.CRITICAL
            override val why = ""
            override val link: SettingsLink? = null
            override fun evaluate(phone: PhoneState): Finding = throw IllegalStateException("boom")
        }
        val report = PostureRunner.run(FakePhoneState(), listOf(broken) + PostureRunner.checks)

        assertEquals(PostureState.UNKNOWN, report.results.first().state)
        assertEquals(PostureRunner.checks.size + 1, report.results.size)
        assertEquals(100, report.score.value)
    }

    @Test
    fun `ids states and severities fit what the server accepts`() {
        // server/api/internal/httpapi/report.go
        val ident = Regex("^[a-z0-9_]{1,64}$")
        val ids = PostureRunner.checks.map { it.id }
        assertEquals("ids are unique", ids.size, ids.toSet().size)
        for (id in ids) assertTrue(id, ident.matches(id))
        assertEquals(setOf("pass", "fail", "unknown"), PostureState.entries.map { it.wire }.toSet())
        assertTrue(setOf("critical", "high", "medium", "low").containsAll(Severity.entries.map { it.wire }))
    }

    @Test
    fun `checks and weights match the table in the architecture document`() {
        // Gradle runs unit tests from android/app.
        val doc = File("../../docs/ARCHITECTURE.md").readText()
        val section = doc.substringAfter("### 8.4 Posture checks and scoring").substringBefore("### 8.5")
        val row = Regex("""^\| `([a-z0-9_]+)` \| (Critical|High|Medium) \|""", RegexOption.MULTILINE)
        val documented = row.findAll(section).map { it.groupValues[1] to it.groupValues[2] }.toList()

        assertEquals(PostureRunner.checks.map { it.id to it.severity.label }, documented)
        val weights = Severity.entries.joinToString(", ") { "${it.wire} ${it.weight}" }
        assertTrue("the document states the weights: $weights", "Weights: $weights." in section)
    }

    @Test
    fun `every check that has a setting to change links to it`() {
        for (check in PostureRunner.checks) {
            val link = check.link
            if (check.id == "root_indicators") {
                assertNull(link)
                continue
            }
            assertNotNull(check.id, link)
            assertTrue(check.id, link!!.path.isNotBlank() && link.targets.isNotEmpty())
            assertTrue(check.id, check.why.isNotBlank())
        }
        for (item in PostureRunner.manualItems) {
            assertTrue(item.title, item.link.targets.isNotEmpty() && item.why.isNotBlank())
        }
    }

    @Test
    fun `the log line carries counts and no item names`() {
        val phone = FakePhoneState(vpn = Read.Ok(VpnState.NOT_VPN), advancedProtection = FakePhoneState.refused)
        val line = finishedLogLine(PostureRunner.run(phone))
        assertEquals("posture finished items=13 pass=10 fail=1 unknown=2 score=49 uncapped=86", line)
        assertEquals("posture finished items=13 pass=0 fail=0 unknown=13 score=none uncapped=none", finishedLogLine(PostureRunner.run(FakePhoneState.refusingEverything())))
    }
}
