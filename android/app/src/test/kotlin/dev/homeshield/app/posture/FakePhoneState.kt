package dev.homeshield.app.posture

import dev.homeshield.app.device.Read
import java.time.LocalDate

/** A phone whose every answer a test can set. The defaults describe a well set up phone. */
class FakePhoneState(
    var deviceSecure: Read<Boolean> = Read.Ok(true),
    var lockComplexity: Read<LockComplexity> = Read.Ok(LockComplexity.MEDIUM),
    var vpn: Read<VpnState> = Read.Ok(VpnState.VPN),
    val global: MutableMap<String, Read<String?>> = mutableMapOf(
        "adb_enabled" to Read.Ok("0"),
        "adb_wifi_enabled" to Read.Ok("0"),
        "development_settings_enabled" to Read.Ok("0"),
        "private_dns_mode" to Read.Ok(null),
        "package_verifier_user_consent" to Read.Ok("1"),
    ),
    val secure: MutableMap<String, Read<String?>> = mutableMapOf(
        "always_on_vpn_lockdown" to Read.Ok("1"),
    ),
    var securityPatch: Read<String> = Read.Ok("2026-12-05"),
    var advancedProtection: Read<Boolean> = Read.Ok(true),
    var installRequesters: Read<List<InstallRequester>> = Read.Ok(emptyList()),
    var rootIndicators: Read<RootIndicators> = Read.Ok(RootIndicators(0, false)),
    var today: LocalDate = LocalDate.of(2026, 12, 25),
) : PhoneState {
    override fun deviceSecure() = deviceSecure
    override fun lockComplexity() = lockComplexity
    override fun vpn() = vpn

    /** A key the test did not set reads as never written, like on a real phone. */
    override fun globalSetting(key: String): Read<String?> = global[key] ?: Read.Ok(null)
    override fun secureSetting(key: String): Read<String?> = secure[key] ?: Read.Ok(null)
    override fun securityPatch() = securityPatch
    override fun advancedProtection() = advancedProtection
    override fun installRequesters() = installRequesters
    override fun rootIndicators() = rootIndicators
    override fun today() = today

    companion object {
        val refused = Read.Refused("SecurityException")

        /** A phone that refuses every read. */
        fun refusingEverything(): FakePhoneState {
            val keys = listOf(
                "adb_enabled", "adb_wifi_enabled", "development_settings_enabled",
                "private_dns_mode", "package_verifier_user_consent",
            )
            return FakePhoneState(
                deviceSecure = refused,
                lockComplexity = refused,
                vpn = refused,
                global = keys.associateWith<String, Read<String?>> { refused }.toMutableMap(),
                secure = mutableMapOf("always_on_vpn_lockdown" to refused),
                securityPatch = refused,
                advancedProtection = refused,
                installRequesters = refused,
                rootIndicators = refused,
            )
        }
    }
}
