package dev.homeshield.app.posture.checks

import dev.homeshield.app.posture.Finding
import dev.homeshield.app.posture.PhoneState
import dev.homeshield.app.posture.PostureCheck
import dev.homeshield.app.posture.SettingsLinks
import dev.homeshield.app.posture.Severity
import dev.homeshield.app.posture.VpnState
import dev.homeshield.app.posture.fail
import dev.homeshield.app.posture.orUnknown
import dev.homeshield.app.posture.pass
import dev.homeshield.app.posture.unknown

class VpnActiveCheck : PostureCheck {
    override val id = "vpn_active"
    override val title = "VPN connected"
    override val severity = Severity.CRITICAL
    override val why = "Without the tunnel, traffic uses the network the phone happens to be on, lookups skip your ad blocker, and the phone cannot reach your server."
    override val link = SettingsLinks.vpn

    override fun evaluate(phone: PhoneState): Finding = phone.vpn().orUnknown { state ->
        when (state) {
            VpnState.VPN -> pass("The active connection is a VPN. Android does not say which VPN app it is; see \"Always-on VPN is WireGuard\" below.")
            VpnState.NOT_VPN -> fail("The active connection is not a VPN.")
            VpnState.NO_NETWORK -> unknown("The phone has no connection right now, so there is nothing to check.")
            VpnState.HELD_WITHOUT_VPN -> fail(
                "The phone has a network but no VPN is up, and Android is giving this app no connection. " +
                    "With \"Block connections without VPN\" on, that is what a dropped tunnel looks like: nothing leaks, and nothing gets through.",
            )
        }
    }
}

class VpnLockdownCheck : PostureCheck {
    override val id = "vpn_lockdown"
    override val title = "Block connections without VPN"
    override val severity = Severity.HIGH
    override val why = "With this off, apps quietly use the open network whenever the VPN drops."
    override val link = SettingsLinks.vpn

    override fun evaluate(phone: PhoneState): Finding = phone.secureSetting(KEY).orUnknown { value ->
        when (value) {
            "1" -> pass("\"Block connections without VPN\" is on.")
            "0" -> fail("\"Block connections without VPN\" is off.")
            // Seen on the owner's phone before any VPN was set up. Not proof
            // that the switch is off, so it is not shown as a failure either.
            null, "" -> unknown("Android has no record of this setting, which normally means always-on VPN has never been set up on this phone.")
            else -> unknown("Android returned a value this app does not recognise.")
        }
    }

    private companion object {
        const val KEY = "always_on_vpn_lockdown"
    }
}
