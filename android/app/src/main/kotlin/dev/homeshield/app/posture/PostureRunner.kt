package dev.homeshield.app.posture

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

object PostureRunner {
    /** Every scored check, in the order of the table in docs/ARCHITECTURE.md section 8.4. */
    val checks: List<PostureCheck> = listOf(
        LockScreenSetCheck(),
        LockStrengthCheck(),
        VpnActiveCheck(),
        VpnLockdownCheck(),
        RootIndicatorsCheck(),
        PatchAgeCheck(),
        AdvancedProtectionCheck(),
        UsbDebuggingCheck(),
        WirelessDebuggingCheck(),
        UnknownSourcesCheck(),
        DeveloperOptionsCheck(),
        PrivateDnsCheck(),
        PlayProtectCheck(),
    )

    /** Protections no API exposes. Shown as reminders and never scored. */
    val manualItems: List<ManualItem> = listOf(
        ManualItem(
            "Always-on VPN is WireGuard",
            "Android does not tell apps which VPN app is set as always-on. Check that it is WireGuard and that \"Always-on VPN\" is switched on.",
            SettingsLinks.vpn,
        ),
        ManualItem(
            "Theft Detection Lock",
            "Locks the screen when the phone senses it has been snatched.",
            SettingsLinks.theftProtection,
        ),
        ManualItem(
            "Offline Device Lock",
            "Locks the screen when a thief takes the phone offline to stop it being found.",
            SettingsLinks.theftProtection,
        ),
        ManualItem(
            "Intrusion Logging",
            "Keeps an encrypted record of device activity that can be examined after a suspected break-in.",
            SettingsLinks.intrusionLogging,
        ),
    )

    /**
     * Runs every check. May block; call it off the main thread. A check that
     * throws is reported as "unknown", so a bug can never show up as a pass.
     */
    fun run(phone: PhoneState, checks: List<PostureCheck> = PostureRunner.checks): PostureReport {
        val results = checks.map { check ->
            val finding = try {
                check.evaluate(phone)
            } catch (e: Exception) {
                unknown("This check failed to run (${e.javaClass.simpleName}).")
            }
            CheckResult(
                id = check.id,
                title = check.title,
                severity = check.severity,
                why = check.why,
                link = check.link,
                state = finding.state,
                detail = finding.detail,
                onDeviceOnly = finding.onDeviceOnly,
            )
        }
        return PostureReport(results, score(results))
    }
}

/** Counts only, so it is safe for the system log. The emulator test in CI waits for it. */
fun finishedLogLine(report: PostureReport): String =
    "posture finished items=${report.results.size}" +
        " pass=${report.score.passed} fail=${report.score.failed} unknown=${report.score.unknown}" +
        " score=${report.score.value ?: "none"} uncapped=${report.score.uncapped ?: "none"}"
