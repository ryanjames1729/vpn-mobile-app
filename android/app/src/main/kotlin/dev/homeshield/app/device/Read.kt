package dev.homeshield.app.device

/**
 * A value read from the phone, or the reason it could not be read. A refusal
 * must reach the code that judges the value as [Refused], never as a default.
 */
sealed interface Read<out T> {
    data class Ok<T>(val value: T) : Read<T>
    data class Refused(val reason: String) : Read<Nothing>
}

/** The values of `AppOpsManager.MODE_*`, repeated so judging code needs no Android class. */
object OpMode {
    const val ALLOWED = 0
    const val IGNORED = 1
    const val ERRORED = 2
    const val DEFAULT = 3
}

/**
 * The rule Android itself applies to an app-op permission: allowed outright,
 * or left on "default" with the permission granted. Most preinstalled apps
 * that hold such access are in the second group. The same rule decides
 * "Allowed" on the Settings pages, so the two should agree.
 */
fun appOpGrantsAccess(mode: Int, permissionGranted: Boolean): Boolean = when (mode) {
    OpMode.ALLOWED -> true
    OpMode.DEFAULT -> permissionGranted
    else -> false
}
