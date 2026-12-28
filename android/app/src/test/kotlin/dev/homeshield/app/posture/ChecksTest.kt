package dev.homeshield.app.posture

import dev.homeshield.app.device.OpMode
import dev.homeshield.app.device.Read
import dev.homeshield.app.posture.checks.AdvancedProtectionCheck
import dev.homeshield.app.posture.checks.DeveloperOptionsCheck
import dev.homeshield.app.posture.checks.LockScreenSetCheck
import dev.homeshield.app.posture.checks.LockStrengthCheck
import dev.homeshield.app.posture.checks.PatchAgeCheck
import dev.homeshield.app.posture.checks.PlayProtectCheck
import dev.homeshield.app.posture.checks.PrivateDnsCheck
import dev.homeshield.app.posture.checks.RootIndicatorsCheck
import dev.homeshield.app.posture.checks.UnknownSourcesCheck
import dev.homeshield.app.posture.checks.UsbDebuggingCheck
import dev.homeshield.app.posture.checks.VpnActiveCheck
import dev.homeshield.app.posture.checks.VpnLockdownCheck
import dev.homeshield.app.posture.checks.WirelessDebuggingCheck
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ChecksTest {
    private val refused = FakePhoneState.refused

    private fun state(check: PostureCheck, phone: PhoneState) = check.evaluate(phone).state

    @Test
    fun `screen lock passes only when a lock is set`() {
        val check = LockScreenSetCheck()
        assertEquals(PostureState.PASS, state(check, FakePhoneState(deviceSecure = Read.Ok(true))))
        assertEquals(PostureState.FAIL, state(check, FakePhoneState(deviceSecure = Read.Ok(false))))
        assertEquals(PostureState.UNKNOWN, state(check, FakePhoneState(deviceSecure = refused)))
    }

    @Test
    fun `lock strength passes for medium and high only`() {
        val check = LockStrengthCheck()
        val expected = mapOf(
            LockComplexity.HIGH to PostureState.PASS,
            LockComplexity.MEDIUM to PostureState.PASS,
            LockComplexity.LOW to PostureState.FAIL,
            LockComplexity.NONE to PostureState.FAIL,
        )
        for ((complexity, want) in expected) {
            assertEquals(complexity.name, want, state(check, FakePhoneState(lockComplexity = Read.Ok(complexity))))
        }
        assertEquals(PostureState.UNKNOWN, state(check, FakePhoneState(lockComplexity = refused)))
    }

    @Test
    fun `vpn passes only when the active connection is a vpn`() {
        val check = VpnActiveCheck()
        assertEquals(PostureState.PASS, state(check, FakePhoneState(vpn = Read.Ok(VpnState.VPN))))
        assertEquals(PostureState.FAIL, state(check, FakePhoneState(vpn = Read.Ok(VpnState.NOT_VPN))))
        assertEquals(PostureState.UNKNOWN, state(check, FakePhoneState(vpn = Read.Ok(VpnState.NO_NETWORK))))
        assertEquals(PostureState.FAIL, state(check, FakePhoneState(vpn = Read.Ok(VpnState.HELD_WITHOUT_VPN))))
        assertEquals(PostureState.UNKNOWN, state(check, FakePhoneState(vpn = refused)))
    }

    @Test
    fun `a tunnel that dropped behind the kill switch is a failure, not nothing to check`() {
        val wifi = SeenNetwork(vpn = false, internet = true)
        val tunnel = SeenNetwork(vpn = true, internet = true)
        // Android gives this app a connection: it decides.
        assertEquals(VpnState.VPN, vpnStateOf(tunnel, emptyList()))
        assertEquals(VpnState.NOT_VPN, vpnStateOf(wifi, emptyList()))
        assertEquals(VpnState.NOT_VPN, vpnStateOf(wifi, listOf(wifi, tunnel)))
        // It gives none. The phone has Wi-Fi and no tunnel: traffic is being held.
        assertEquals(VpnState.HELD_WITHOUT_VPN, vpnStateOf(null, listOf(wifi)))
        // It gives none, but the tunnel is up: this app is only being kept quiet for now.
        assertEquals(VpnState.VPN, vpnStateOf(null, listOf(wifi, tunnel)))
        assertEquals(VpnState.VPN, vpnStateOf(null, listOf(tunnel)))
        // The phone really has nothing: airplane mode.
        assertEquals(VpnState.NO_NETWORK, vpnStateOf(null, emptyList()))
        assertEquals(VpnState.NO_NETWORK, vpnStateOf(null, listOf(SeenNetwork(vpn = false, internet = false))))
    }

    @Test
    fun `kill switch is unknown when android has no record of it`() {
        val check = VpnLockdownCheck()
        fun with(value: Read<String?>) = FakePhoneState().apply { secure["always_on_vpn_lockdown"] = value }
        assertEquals(PostureState.PASS, state(check, with(Read.Ok("1"))))
        assertEquals(PostureState.FAIL, state(check, with(Read.Ok("0"))))
        assertEquals(PostureState.UNKNOWN, state(check, with(Read.Ok(null))))
        assertEquals(PostureState.UNKNOWN, state(check, with(Read.Ok(""))))
        assertEquals(PostureState.UNKNOWN, state(check, with(Read.Ok("2"))))
        assertEquals(PostureState.UNKNOWN, state(check, with(refused)))
    }

    @Test
    fun `debugging switches pass only on a stored zero`() {
        val switches = mapOf(
            UsbDebuggingCheck() to "adb_enabled",
            WirelessDebuggingCheck() to "adb_wifi_enabled",
            DeveloperOptionsCheck() to "development_settings_enabled",
        )
        for ((check, key) in switches) {
            fun with(value: Read<String?>) = FakePhoneState().apply { global[key] = value }
            assertEquals(key, PostureState.PASS, state(check, with(Read.Ok("0"))))
            assertEquals(key, PostureState.FAIL, state(check, with(Read.Ok("1"))))
            assertEquals(key, PostureState.UNKNOWN, state(check, with(Read.Ok(null))))
            assertEquals(key, PostureState.UNKNOWN, state(check, with(Read.Ok(""))))
            assertEquals(key, PostureState.UNKNOWN, state(check, with(Read.Ok("true"))))
            assertEquals(key, PostureState.UNKNOWN, state(check, with(refused)))
        }
    }

    @Test
    fun `each debugging switch reads its own key`() {
        // Turning one switch on must fail that check and no other.
        val checks = listOf(UsbDebuggingCheck(), WirelessDebuggingCheck(), DeveloperOptionsCheck())
        val keys = listOf("adb_enabled", "adb_wifi_enabled", "development_settings_enabled")
        for ((index, key) in keys.withIndex()) {
            val phone = FakePhoneState().apply { global[key] = Read.Ok("1") }
            val failing = checks.filter { state(it, phone) == PostureState.FAIL }
            assertEquals(key, listOf(checks[index]), failing)
        }
    }

    @Test
    fun `patch age passes up to sixty days`() {
        val check = PatchAgeCheck()
        fun on(today: LocalDate, patch: String = "2026-12-05") =
            state(check, FakePhoneState(securityPatch = Read.Ok(patch), today = today))

        assertEquals(PostureState.PASS, on(LocalDate.of(2026, 12, 5)))
        assertEquals(PostureState.PASS, on(LocalDate.of(2027, 2, 3))) // 60 days
        assertEquals(PostureState.FAIL, on(LocalDate.of(2027, 2, 4))) // 61 days
        assertEquals(PostureState.FAIL, on(LocalDate.of(2028, 1, 1)))
    }

    @Test
    fun `patch age does not trust a clock that is behind the patch`() {
        val check = PatchAgeCheck()
        fun on(today: LocalDate) = state(check, FakePhoneState(securityPatch = Read.Ok("2026-12-05"), today = today))

        // A few days ahead is normal around a release.
        assertEquals(PostureState.PASS, on(LocalDate.of(2026, 12, 1)))
        assertEquals(PostureState.PASS, on(LocalDate.of(2026, 11, 4))) // 31 days ahead
        assertEquals(PostureState.UNKNOWN, on(LocalDate.of(2026, 11, 3))) // 32 days ahead
        assertEquals(PostureState.UNKNOWN, on(LocalDate.of(2020, 1, 1)))
    }

    @Test
    fun `patch age is unknown when the level is not a date`() {
        val check = PatchAgeCheck()
        for (patch in listOf("", "unknown", "2026-13-40", "December 2026")) {
            assertEquals(patch, PostureState.UNKNOWN, state(check, FakePhoneState(securityPatch = Read.Ok(patch))))
        }
        assertEquals(PostureState.UNKNOWN, state(check, FakePhoneState(securityPatch = refused)))
    }

    @Test
    fun `patch age reports the age it judged`() {
        val finding = PatchAgeCheck().evaluate(FakePhoneState(today = LocalDate.of(2026, 12, 25)))
        assertTrue(finding.detail, "2026-12-05" in finding.detail && "20 days" in finding.detail)
    }

    @Test
    fun `advanced protection follows the reading`() {
        val check = AdvancedProtectionCheck()
        assertEquals(PostureState.PASS, state(check, FakePhoneState(advancedProtection = Read.Ok(true))))
        assertEquals(PostureState.FAIL, state(check, FakePhoneState(advancedProtection = Read.Ok(false))))
        assertEquals(PostureState.UNKNOWN, state(check, FakePhoneState(advancedProtection = refused)))
    }

    @Test
    fun `play protect passes only through advanced protection`() {
        val check = PlayProtectCheck()
        assertEquals(PostureState.PASS, state(check, FakePhoneState(advancedProtection = Read.Ok(true))))

        // The consent setting is a hint. Whatever it says, it never makes a pass or a fail.
        for (consent in listOf<Read<String?>>(Read.Ok("1"), Read.Ok("-1"), Read.Ok("0"), Read.Ok(null), refused)) {
            for (advanced in listOf<Read<Boolean>>(Read.Ok(false), refused)) {
                val phone = FakePhoneState(advancedProtection = advanced)
                phone.global["package_verifier_user_consent"] = consent
                assertEquals("$consent / $advanced", PostureState.UNKNOWN, state(check, phone))
            }
        }
    }

    @Test
    fun `play protect hint follows the consent setting`() {
        val check = PlayProtectCheck()
        fun detail(consent: String?) = check.evaluate(
            FakePhoneState(advancedProtection = Read.Ok(false)).apply {
                global["package_verifier_user_consent"] = Read.Ok(consent)
            },
        ).detail
        assertTrue("suggests scanning is on" in detail("1"))
        assertTrue("may be off" in detail("-1"))
        assertTrue("suggests" !in detail(null))
    }

    @Test
    fun `private dns fails only for a provider hostname`() {
        val check = PrivateDnsCheck()
        fun with(value: Read<String?>) = FakePhoneState().apply { global["private_dns_mode"] = value }
        assertEquals(PostureState.PASS, state(check, with(Read.Ok(null))))
        assertEquals(PostureState.PASS, state(check, with(Read.Ok(""))))
        assertEquals(PostureState.PASS, state(check, with(Read.Ok("opportunistic"))))
        assertEquals(PostureState.PASS, state(check, with(Read.Ok("off"))))
        assertEquals(PostureState.FAIL, state(check, with(Read.Ok("hostname"))))
        assertEquals(PostureState.UNKNOWN, state(check, with(Read.Ok("something_new"))))
        assertEquals(PostureState.UNKNOWN, state(check, with(refused)))
    }

    @Test
    fun `root indicators fail on either sign`() {
        val check = RootIndicatorsCheck()
        fun with(su: Int, testKeys: Boolean) = FakePhoneState(rootIndicators = Read.Ok(RootIndicators(su, testKeys)))
        assertEquals(PostureState.PASS, state(check, with(0, false)))
        assertEquals(PostureState.FAIL, state(check, with(1, false)))
        assertEquals(PostureState.FAIL, state(check, with(0, true)))
        assertEquals(PostureState.FAIL, state(check, with(3, true)))
        assertEquals(PostureState.UNKNOWN, state(check, FakePhoneState(rootIndicators = refused)))
    }

    @Test
    fun `a clean root check says how little it proves`() {
        val detail = RootIndicatorsCheck().evaluate(FakePhoneState()).detail
        assertTrue(detail, "weak check" in detail && "cannot" in detail)
    }

    private fun app(name: String, mode: Int, granted: Boolean = false) =
        InstallRequester(label = name, packageName = "com.example.$name", mode = mode, permissionGranted = granted)

    @Test
    fun `an app may install when allowed or on default with the permission granted`() {
        assertTrue(UnknownSourcesCheck.mayInstall(app("a", OpMode.ALLOWED)))
        assertTrue(UnknownSourcesCheck.mayInstall(app("a", OpMode.ALLOWED, granted = true)))
        assertTrue(UnknownSourcesCheck.mayInstall(app("a", OpMode.DEFAULT, granted = true)))
        assertEquals(false, UnknownSourcesCheck.mayInstall(app("a", OpMode.DEFAULT)))
        assertEquals(false, UnknownSourcesCheck.mayInstall(app("a", OpMode.ERRORED, granted = true)))
        assertEquals(false, UnknownSourcesCheck.mayInstall(app("a", OpMode.IGNORED, granted = true)))
        assertEquals(false, UnknownSourcesCheck.mayInstall(app("a", 99, granted = true)))
    }

    @Test
    fun `unknown sources passes when no app may install`() {
        val check = UnknownSourcesCheck()
        // What the owner's phone reported: nine apps ask, all on default, none granted.
        val asOnThePhone = List(9) { app("app$it", OpMode.DEFAULT) }
        assertEquals(PostureState.PASS, state(check, FakePhoneState(installRequesters = Read.Ok(asOnThePhone))))
        assertEquals(PostureState.PASS, state(check, FakePhoneState(installRequesters = Read.Ok(emptyList()))))
        assertEquals(PostureState.UNKNOWN, state(check, FakePhoneState(installRequesters = refused)))
    }

    @Test
    fun `unknown sources names the allowed apps on screen only`() {
        val apps = listOf(app("zebra", OpMode.ALLOWED), app("quiet", OpMode.DEFAULT), app("alpha", OpMode.DEFAULT, granted = true))
        val finding = UnknownSourcesCheck().evaluate(FakePhoneState(installRequesters = Read.Ok(apps)))

        assertEquals(PostureState.FAIL, finding.state)
        assertEquals(listOf("alpha (com.example.alpha)", "zebra (com.example.zebra)"), finding.onDeviceOnly)
        assertTrue(finding.detail, "2 apps" in finding.detail)
        // The sentence that could one day be sent or logged must not carry app names.
        assertTrue("zebra" !in finding.detail && "alpha" !in finding.detail)
    }
}
