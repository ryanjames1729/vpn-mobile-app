package dev.homeshield.app.diagnostics

/**
 * Counts app-op modes returned for a set of apps.
 *
 * The integer values are those of `AppOpsManager.MODE_*`. They are repeated
 * here so this class has no Android dependency and can be unit tested.
 */
class ModeTally {
    var allowed = 0
        private set
    var ignored = 0
        private set
    var errored = 0
        private set
    var default = 0
        private set
    var foreground = 0
        private set
    var other = 0
        private set
    var securityExceptions = 0
        private set
    var otherExceptions = 0
        private set

    val total: Int
        get() = allowed + ignored + errored + default + foreground + other + securityExceptions + otherExceptions

    fun record(mode: Int) {
        when (mode) {
            MODE_ALLOWED -> allowed++
            MODE_IGNORED -> ignored++
            MODE_ERRORED -> errored++
            MODE_DEFAULT -> default++
            MODE_FOREGROUND -> foreground++
            else -> other++
        }
    }

    fun recordException(e: Exception) {
        if (e is SecurityException) securityExceptions++ else otherExceptions++
    }

    /** True when every single call was refused: reading other apps' modes is not possible. */
    val fullyBlocked: Boolean
        get() = total > 0 && securityExceptions == total

    /** True when no call was refused or failed. */
    val clean: Boolean
        get() = securityExceptions == 0 && otherExceptions == 0

    fun format(): String =
        "allowed=$allowed ignored=$ignored errored=$errored default=$default " +
            "foreground=$foreground other=$other refused=$securityExceptions failed=$otherExceptions"

    companion object {
        const val MODE_ALLOWED = 0
        const val MODE_IGNORED = 1
        const val MODE_ERRORED = 2
        const val MODE_DEFAULT = 3
        const val MODE_FOREGROUND = 4
    }
}
