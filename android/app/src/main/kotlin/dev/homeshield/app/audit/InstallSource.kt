package dev.homeshield.app.audit

/**
 * Where an installed app came from, as far as Android will say. [wire] is the
 * word sent to the server in a check-in (docs/ARCHITECTURE.md section 5.1).
 */
enum class InstallSource(val wire: String) {
    PLAY("play"),

    /** Installed by some other app: another store, a browser, a device-management tool. */
    OTHER_STORE("other_installer"),
    LOCAL_FILE("local_file"),
    ADB("adb"),
    PREINSTALLED("preinstalled"),
    UNKNOWN("unknown"),
}

/**
 * Classifies an app from what `PackageManager.getInstallSourceInfo` reports.
 *
 * [packageSource] takes the values of `PackageInstaller.PACKAGE_SOURCE_*`,
 * repeated below so this stays free of Android classes and unit testable.
 *
 * The order of the checks matters: the installer of record is the strongest
 * signal, then the declared package source, then whether it is a system app.
 *
 * An `adb install` on Android 17 leaves no installer of record; the shell
 * shows up only as the [initiator] (seen on a Pixel 8 Pro, 2026-12-24).
 */
fun classifyInstallSource(
    installer: String?,
    packageSource: Int,
    isSystemApp: Boolean,
    initiator: String? = null,
): InstallSource =
    when {
        installer == PLAY_STORE -> InstallSource.PLAY
        installer == ADB_SHELL -> InstallSource.ADB
        installer == null && initiator == ADB_SHELL && !isSystemApp -> InstallSource.ADB
        installer in FILE_INSTALLERS -> InstallSource.LOCAL_FILE
        packageSource == PACKAGE_SOURCE_LOCAL_FILE || packageSource == PACKAGE_SOURCE_DOWNLOADED_FILE ->
            InstallSource.LOCAL_FILE
        installer != null -> InstallSource.OTHER_STORE
        isSystemApp -> InstallSource.PREINSTALLED
        else -> InstallSource.UNKNOWN
    }

/** Sideloaded: put on the phone by hand, from a file or over a cable, or with no record of how. */
fun InstallSource.isSideloaded(): Boolean =
    this == InstallSource.LOCAL_FILE || this == InstallSource.ADB || this == InstallSource.UNKNOWN

/** Everything the audit must name: not from Play and not part of the system image. */
fun InstallSource.isOutsidePlay(): Boolean =
    this != InstallSource.PLAY && this != InstallSource.PREINSTALLED

const val PLAY_STORE = "com.android.vending"
const val ADB_SHELL = "com.android.shell"
val FILE_INSTALLERS = setOf("com.google.android.packageinstaller", "com.android.packageinstaller")

const val PACKAGE_SOURCE_UNSPECIFIED = 0
const val PACKAGE_SOURCE_OTHER = 1
const val PACKAGE_SOURCE_STORE = 2
const val PACKAGE_SOURCE_LOCAL_FILE = 3
const val PACKAGE_SOURCE_DOWNLOADED_FILE = 4
