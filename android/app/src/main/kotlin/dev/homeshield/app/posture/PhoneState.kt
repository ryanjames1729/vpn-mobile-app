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
