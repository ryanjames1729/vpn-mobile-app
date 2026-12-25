package dev.homeshield.app.posture.checks

import dev.homeshield.app.posture.Finding
import dev.homeshield.app.posture.PhoneState
import dev.homeshield.app.posture.PostureCheck
import dev.homeshield.app.posture.Read
import dev.homeshield.app.posture.SettingsLinks
import dev.homeshield.app.posture.Severity
import dev.homeshield.app.posture.fail
import dev.homeshield.app.posture.orUnknown
import dev.homeshield.app.posture.pass
import dev.homeshield.app.posture.unknown

/**
 * A switch stored as "0" or "1" that should be off. Anything else, including
 * a key that has never been written, is "unknown": on the owner's phone all
 * three keys below hold "0" when off, so a missing value is not a known state.
 */
private fun shouldBeOff(read: Read<String?>, name: String): Finding = read.orUnknown { value ->
    when (value) {
        "0" -> pass("$name is off.")
        "1" -> fail("$name is on.")
        null, "" -> unknown("Android has no record of this setting.")
        else -> unknown("Android returned a value this app does not recognise.")
    }
}

class UsbDebuggingCheck : PostureCheck {
    override val id = "usb_debugging"
    override val title = "USB debugging"
    override val severity = Severity.HIGH
    override val why = "With USB debugging on, a computer the phone has trusted can install apps and read data over the cable. Turn it on only while updating homeshield."
    override val link = SettingsLinks.developerOptions

    override fun evaluate(phone: PhoneState): Finding = shouldBeOff(phone.globalSetting("adb_enabled"), "USB debugging")
}

class WirelessDebuggingCheck : PostureCheck {
    override val id = "wireless_debugging"
    override val title = "Wireless debugging"
    override val severity = Severity.HIGH
    override val why = "Wireless debugging gives the same access as USB debugging to a paired computer on the same Wi-Fi network."
    override val link = SettingsLinks.developerOptions

    override fun evaluate(phone: PhoneState): Finding = shouldBeOff(phone.globalSetting("adb_wifi_enabled"), "Wireless debugging")
}

class DeveloperOptionsCheck : PostureCheck {
    override val id = "developer_options"
    override val title = "Developer options"
    override val severity = Severity.MEDIUM
    override val why = "Developer options expose switches that weaken the phone, and USB debugging can only be turned on while they are on."
    override val link = SettingsLinks.developerOptions

    override fun evaluate(phone: PhoneState): Finding =
        shouldBeOff(phone.globalSetting("development_settings_enabled"), "Developer options")
}
