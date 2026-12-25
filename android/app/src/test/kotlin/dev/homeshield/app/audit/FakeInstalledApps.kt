package dev.homeshield.app.audit

import dev.homeshield.app.device.OpMode
import dev.homeshield.app.device.Read

/** A phone whose every answer a test can set. */
class FakeInstalledApps(
    var apps: Read<List<RawApp>> = Read.Ok(emptyList()),
    var accessibilityApi: Read<Set<String>> = Read.Ok(emptySet()),
    var accessibilitySetting: Read<Set<String>> = Read.Ok(emptySet()),
    var deviceAdmins: Read<Set<String>> = Read.Ok(emptySet()),
    var notificationListeners: Read<Set<String>> = Read.Ok(emptySet()),
) : InstalledApps {
    override fun apps() = apps
    override fun accessibilityFromApi() = accessibilityApi
    override fun accessibilityFromSetting() = accessibilitySetting
    override fun deviceAdmins() = deviceAdmins
    override fun notificationListeners() = notificationListeners

    companion object {
        val refused = Read.Refused("SecurityException")

        fun play(name: String, ops: Map<AccessKind, OpReading> = emptyMap(), installedAt: Long = 1_000) = RawApp(
            packageName = "com.example.$name", label = name.replaceFirstChar { it.uppercase() }, isSystem = false,
            firstInstalledMillis = installedAt,
            install = RawInstall(PLAY_STORE, "Google Play Store", PLAY_STORE, PACKAGE_SOURCE_STORE), ops = ops,
        )

        fun system(name: String, ops: Map<AccessKind, OpReading> = emptyMap()) = RawApp(
            packageName = "com.android.$name", label = name.replaceFirstChar { it.uppercase() }, isSystem = true,
            firstInstalledMillis = 0, install = RawInstall(null, null, null, PACKAGE_SOURCE_UNSPECIFIED), ops = ops,
        )

        /** Installed with `adb install`, as seen on the owner's phone: no installer, the shell as initiator. */
        fun adb(name: String, ops: Map<AccessKind, OpReading> = emptyMap(), installedAt: Long = 1_000) = RawApp(
            packageName = "org.side.$name", label = name.replaceFirstChar { it.uppercase() }, isSystem = false,
            firstInstalledMillis = installedAt,
            install = RawInstall(null, null, ADB_SHELL, PACKAGE_SOURCE_OTHER), ops = ops,
        )

        fun fromFile(name: String, ops: Map<AccessKind, OpReading> = emptyMap()) = RawApp(
            packageName = "org.file.$name", label = name.replaceFirstChar { it.uppercase() }, isSystem = false,
            firstInstalledMillis = 1_000,
            install = RawInstall("com.google.android.packageinstaller", "Package installer", "com.android.documentsui", PACKAGE_SOURCE_LOCAL_FILE),
            ops = ops,
        )

        /** Installed by another app, like the one Chrome installed on the owner's phone. */
        fun byChrome(name: String) = RawApp(
            packageName = "org.web.$name", label = name.replaceFirstChar { it.uppercase() }, isSystem = false,
            firstInstalledMillis = 1_000,
            install = RawInstall("com.android.chrome", "Chrome", "com.android.chrome", PACKAGE_SOURCE_UNSPECIFIED),
            ops = emptyMap(),
        )

        fun allowed() = OpReading(OpMode.ALLOWED, permissionGranted = false)
        fun defaultGranted() = OpReading(OpMode.DEFAULT, permissionGranted = true)
        fun defaultNotGranted() = OpReading(OpMode.DEFAULT, permissionGranted = false)
        fun switchedOff() = OpReading(OpMode.ERRORED, permissionGranted = true)
        fun refusedOp() = OpReading(null, permissionGranted = false)
    }
}

fun audit(phone: InstalledApps): AuditSnapshot = (buildAudit(phone) as Read.Ok).value
