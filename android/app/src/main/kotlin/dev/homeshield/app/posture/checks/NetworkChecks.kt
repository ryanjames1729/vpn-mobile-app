package dev.homeshield.app.posture.checks

import dev.homeshield.app.posture.Finding
import dev.homeshield.app.posture.InstallRequester
import dev.homeshield.app.posture.OpMode
import dev.homeshield.app.posture.PhoneState
import dev.homeshield.app.posture.PostureCheck
import dev.homeshield.app.posture.SettingsLinks
import dev.homeshield.app.posture.Severity
import dev.homeshield.app.posture.fail
import dev.homeshield.app.posture.orUnknown
import dev.homeshield.app.posture.pass
import dev.homeshield.app.posture.unknown

/**
 * Judged for this setup, not in general: lookups are meant to reach AdGuard
 * Home on the server through the tunnel. A Private DNS provider sends them
 * elsewhere, so it fails here even though it is a sound choice on its own.
 */
class PrivateDnsCheck : PostureCheck {
    override val id = "private_dns"
    override val title = "Private DNS"
    override val severity = Severity.MEDIUM
    override val why = "With a Private DNS provider set, lookups go to that provider and not to AdGuard on your server, so blocking and the query log are bypassed."
    override val link = SettingsLinks.privateDns

    override fun evaluate(phone: PhoneState): Finding = phone.globalSetting("private_dns_mode").orUnknown { mode ->
        when (mode) {
            // Never changed: Android's default, which is Automatic.
            null, "" -> pass("Private DNS is on Automatic (the default), so lookups follow the tunnel.")
            "opportunistic" -> pass("Private DNS is on Automatic, so lookups follow the tunnel.")
            "off" -> pass("Private DNS is off, so lookups follow the tunnel.")
            "hostname" -> fail("A Private DNS provider is set.")
            else -> unknown("Android returned a mode this app does not recognise.")
        }
    }
}

class UnknownSourcesCheck : PostureCheck {
    override val id = "unknown_sources"
    override val title = "Install unknown apps"
    override val severity = Severity.HIGH
    override val why = "An app with this permission can install other apps from outside the Play Store."
    override val link = SettingsLinks.unknownSources

    override fun evaluate(phone: PhoneState): Finding = phone.installRequesters().orUnknown { apps ->
        val allowed = apps.filter(::mayInstall)
        if (allowed.isEmpty()) {
            pass("No app is allowed to install other apps.")
        } else {
            val count = if (allowed.size == 1) "1 app is" else "${allowed.size} apps are"
            fail("$count allowed to install other apps.", allowed.map { "${it.label} (${it.packageName})" }.sorted())
        }
    }

    companion object {
        /**
         * The rule Android itself applies: allowed outright, or left on
         * "default" with the permission granted. The same rule decides
         * "Allowed" on the Settings page, so the two should agree.
         */
        fun mayInstall(app: InstallRequester): Boolean = when (app.mode) {
            OpMode.ALLOWED -> true
            OpMode.DEFAULT -> app.permissionGranted
            else -> false
        }
    }
}
