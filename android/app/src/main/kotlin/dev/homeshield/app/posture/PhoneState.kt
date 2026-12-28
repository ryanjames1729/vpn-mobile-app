package dev.homeshield.app.posture

import dev.homeshield.app.device.Read
import java.time.LocalDate

/** Android's lock screen strength buckets. */
enum class LockComplexity { NONE, LOW, MEDIUM, HIGH }

enum class VpnState {
    /** The phone has no connection at all right now. */
    NO_NETWORK,
    NOT_VPN,
    VPN,

    /**
     * The phone has a network, no VPN is up on it, and Android gives this app
     * no connection. That is what "Block connections without VPN" does while
     * the tunnel is down.
     */
    HELD_WITHOUT_VPN,
}

/** One network as Android lists it: whether it is a VPN, and whether it offers internet access. */
data class SeenNetwork(val vpn: Boolean, val internet: Boolean)

/**
 * Decides the VPN state from the connection Android gives this app ([active],
 * null when it gives none) and every network the phone has ([all]).
 *
 * Android gives an app no connection when it is holding that app's traffic.
 * With the kill switch on and the tunnel down that is every app, so "no
 * connection" must not be read as "nothing to check": it is the moment the
 * owner most needs to be told the tunnel is down.
 */
fun vpnStateOf(active: SeenNetwork?, all: List<SeenNetwork>): VpnState = when {
    active != null -> if (active.vpn) VpnState.VPN else VpnState.NOT_VPN
    // No connection for this app right now (for example while the phone is dozing), but the tunnel is up.
    all.any { it.vpn } -> VpnState.VPN
    all.any { it.internet } -> VpnState.HELD_WITHOUT_VPN
    else -> VpnState.NO_NETWORK
}

data class RootIndicators(val suBinaries: Int, val testKeysBuild: Boolean)

/** An app that asks for the right to install other apps, and what Android says about it. */
data class InstallRequester(
    val label: String,
    val packageName: String,
    /** The app-op mode, one of [dev.homeshield.app.device.OpMode]. */
    val mode: Int,
    /** Whether the package manager reports the permission itself as granted. */
    val permissionGranted: Boolean,
)

/**
 * Everything the posture checks ask the phone. The real implementation is
 * [AndroidPhoneState]; tests use a fake. Every read can be refused, and a
 * refusal must reach the check as [Read.Refused], never as a default value.
 */
interface PhoneState {
    fun deviceSecure(): Read<Boolean>
    fun lockComplexity(): Read<LockComplexity>
    fun vpn(): Read<VpnState>

    /** A `Settings.Global` value. Null inside [Read.Ok] means the key has never been written. */
    fun globalSetting(key: String): Read<String?>

    /** A `Settings.Secure` value. Null inside [Read.Ok] means the key has never been written. */
    fun secureSetting(key: String): Read<String?>

    /** The security patch level as the system reports it, normally `YYYY-MM-DD`. */
    fun securityPatch(): Read<String>
    fun advancedProtection(): Read<Boolean>
    fun installRequesters(): Read<List<InstallRequester>>
    fun rootIndicators(): Read<RootIndicators>
    fun today(): LocalDate
}
