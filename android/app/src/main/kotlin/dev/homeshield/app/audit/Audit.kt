package dev.homeshield.app.audit

/**
 * A kind of access that lets an app see or do far more than an ordinary one.
 * [wire] is the word sent to the server; [settingsName] is what Android's
 * Settings calls the page that lists it.
 */
enum class AccessKind(val wire: String, val title: String, val settingsName: String, val why: String) {
    ACCESSIBILITY(
        "accessibility", "Accessibility", "Accessibility",
        "An accessibility service can read the screen and tap and type for you. It is the access stalkerware and banking malware ask for.",
    ),
    DEVICE_ADMIN(
        "device_admin", "Device admin", "Device admin apps",
        "A device admin app can lock the phone, change the screen lock rules and make itself hard to remove.",
    ),
    NOTIFICATION_LISTENER(
        "notification_listener", "Notification access", "Notification read, reply and control",
        "An app with notification access reads every notification, including messages and sign-in codes.",
    ),
    OVERLAY(
        "overlay", "Display over other apps", "Display over other apps",
        "An app that can draw over others can cover a screen with a fake one, or hide what you are approving.",
    ),
    USAGE_ACCESS(
        "usage_access", "Usage access", "Usage access",
        "An app with usage access sees which apps you use and when.",
    ),
    ALL_FILES(
        "all_files", "All files access", "All files access",
        "An app with all files access can read and change everything in shared storage.",
    ),
    INSTALL_PACKAGES(
        "install_packages", "Install unknown apps", "Install unknown apps",
        "An app with this permission can install other apps from outside the Play Store.",
    ),
}

/** The kinds whose grant is an app-op that the phone lets this app read. */
val APP_OP_KINDS = listOf(
    AccessKind.OVERLAY, AccessKind.USAGE_ACCESS, AccessKind.ALL_FILES, AccessKind.INSTALL_PACKAGES,
)

/** One installed app, as the audit shows it. */
data class AuditedApp(
    val packageName: String,
    val label: String,
    val source: InstallSource,
    /** The package that installed it, when Android records one. */
    val installer: String?,
    val installerLabel: String?,
    val firstInstalledMillis: Long,
)

/** How sure the audit is about one kind of access. */
enum class AccessBasis(val wire: String?) {
    /** Android reported which apps really hold it. */
    GRANTED("granted"),

    /** Android refused to say, so these are the apps that have asked for it. */
    REQUESTED("requested"),

    /** Nothing could be read. The screen says so and never shows "none". */
    UNREADABLE(null),
}

data class KindResult(
    val kind: AccessKind,
    val basis: AccessBasis,
    /** Package names, sorted. Empty with [AccessBasis.UNREADABLE]. */
    val packages: List<String>,
    /** Why the reading is weaker than usual, for the screen. Null when there is nothing to add. */
    val note: String? = null,
)

/** The whole audit at one moment. Stays on the phone; see [riskyApps] for what may be sent. */
data class AuditSnapshot(
    val apps: Map<String, AuditedApp>,
    val total: Int,
    val preinstalled: Int,
    val kinds: List<KindResult>,
    /** Apps whose install source could not be read at all. */
    val sourceFailures: Int,
) {
    fun kind(kind: AccessKind): KindResult = kinds.first { it.kind == kind }

    /** Apps not from Play and not part of the system image, sideloaded ones first. */
    val outsidePlay: List<AuditedApp>
        get() = apps.values.filter { it.source.isOutsidePlay() }
            .sortedWith(compareBy({ !it.source.isSideloaded() }, { it.label.lowercase() }, { it.packageName }))

    /** The kinds of access each app holds, for apps that hold any. */
    val accessByPackage: Map<String, List<AccessKind>>
        get() = kinds.flatMap { result -> result.packages.map { it to result.kind } }
            .groupBy({ it.first }, { it.second })

    fun installedSince(cutoffMillis: Long): List<AuditedApp> =
        apps.values.filter { it.firstInstalledMillis >= cutoffMillis && it.source != InstallSource.PREINSTALLED }
            .sortedByDescending { it.firstInstalledMillis }
}

/** Says where an app came from in words, naming the installer when there is one. */
fun describeSource(app: AuditedApp): String = when (app.source) {
    InstallSource.PLAY -> "From the Play Store"
    InstallSource.PREINSTALLED -> "Preinstalled"
    InstallSource.LOCAL_FILE -> "Sideloaded: installed from a file"
    InstallSource.ADB -> "Sideloaded: installed from a computer over adb"
    InstallSource.UNKNOWN -> "Sideloaded: Android has no record of who installed it"
    InstallSource.OTHER_STORE -> {
        val who = when {
            app.installer == null -> "another app"
            app.installerLabel == null || app.installerLabel == app.installer -> app.installer
            else -> "${app.installerLabel} (${app.installer})"
        }
        "Not from Play: installed by $who"
    }
}
