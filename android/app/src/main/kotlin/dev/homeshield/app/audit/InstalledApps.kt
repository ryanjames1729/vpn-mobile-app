package dev.homeshield.app.audit

import dev.homeshield.app.device.OpMode
import dev.homeshield.app.device.Read
import dev.homeshield.app.device.appOpGrantsAccess

/** What Android says about one app-op permission an app has asked for. */
data class OpReading(
    /** The app-op mode, one of [OpMode]. Null when Android refused to report it. */
    val mode: Int?,
    /** Whether the package manager reports the permission itself as granted. */
    val permissionGranted: Boolean,
)

/** One installed app as the phone reports it, before any judgement. */
data class RawApp(
    val packageName: String,
    val label: String,
    val isSystem: Boolean,
    val firstInstalledMillis: Long,
    /** Null when Android refused to say where the app came from. */
    val install: RawInstall?,
    /** One entry for each app-op kind the app's manifest asks for. */
    val ops: Map<AccessKind, OpReading>,
)

data class RawInstall(
    val installer: String?,
    val installerLabel: String?,
    val initiator: String?,
    /** One of the `PACKAGE_SOURCE_*` values in InstallSource.kt. */
    val packageSource: Int,
)

/**
 * Everything the audit asks the phone. The real implementation is
 * [AndroidInstalledApps]; tests use a fake.
 */
interface InstalledApps {
    fun apps(): Read<List<RawApp>>

    /** Packages with an accessibility service switched on, from the accessibility API. */
    fun accessibilityFromApi(): Read<Set<String>>

    /** The same, read from the setting that stores the switched-on services. */
    fun accessibilityFromSetting(): Read<Set<String>>
    fun deviceAdmins(): Read<Set<String>>
    fun notificationListeners(): Read<Set<String>>
}

/** The packages named in a colon-separated list of `package/class` components. */
fun packagesOfComponents(setting: String?): Set<String> =
    setting.orEmpty().split(':')
        .map { it.substringBefore('/').trim() }
        .filter { it.isNotEmpty() }
        .toSet()

const val MAX_LABEL_LENGTH = 40

/**
 * An app chooses its own name, and the name is shown on screen and in
 * notifications next to homeshield's own words. So it is cut to one short
 * line: line breaks and invisible or direction-changing characters are
 * removed, so a name cannot pose as a second line of a notification. An
 * empty name becomes [fallback], the package name.
 */
fun cleanLabel(raw: String?, fallback: String): String {
    val oneLine = buildString {
        for (c in raw.orEmpty()) {
            when (Character.getType(c).toByte()) {
                Character.CONTROL, Character.FORMAT, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR,
                Character.SPACE_SEPARATOR, Character.PRIVATE_USE, Character.UNASSIGNED,
                -> append(' ')
                else -> append(c)
            }
        }
    }.trim().replace(Regex(" +"), " ")
    return when {
        oneLine.isEmpty() -> fallback
        oneLine.length <= MAX_LABEL_LENGTH -> oneLine
        else -> oneLine.take(MAX_LABEL_LENGTH - 1).trimEnd() + "\u2026"
    }
}

/**
 * Builds the audit from what the phone reported. Pure, so every rule in it
 * is unit tested.
 */
fun buildAudit(phone: InstalledApps): Read<AuditSnapshot> {
    val raw = when (val read = phone.apps()) {
        is Read.Refused -> return read
        is Read.Ok -> read.value
    }

    var sourceFailures = 0
    val apps = raw.associate { app ->
        val install = app.install
        if (install == null) sourceFailures++
        val source = if (install == null) {
            if (app.isSystem) InstallSource.PREINSTALLED else InstallSource.UNKNOWN
        } else {
            classifyInstallSource(install.installer, install.packageSource, app.isSystem, install.initiator)
        }
        app.packageName to AuditedApp(
            packageName = app.packageName,
            label = cleanLabel(app.label, app.packageName),
            source = source,
            installer = install?.installer,
            installerLabel = install?.installerLabel?.let { cleanLabel(it, install.installer.orEmpty()) },
            firstInstalledMillis = app.firstInstalledMillis,
        )
    }

    val kinds = listOf(
        accessibility(phone),
        fromSet(AccessKind.DEVICE_ADMIN, phone.deviceAdmins()),
        fromSet(AccessKind.NOTIFICATION_LISTENER, phone.notificationListeners()),
    ) + APP_OP_KINDS.map { appOpKind(it, raw) }

    return Read.Ok(
        AuditSnapshot(
            apps = apps,
            total = raw.size,
            preinstalled = apps.values.count { it.source == InstallSource.PREINSTALLED },
            kinds = kinds,
            sourceFailures = sourceFailures,
        ),
    )
}

private fun fromSet(kind: AccessKind, read: Read<Set<String>>): KindResult = when (read) {
    is Read.Ok -> KindResult(kind, AccessBasis.GRANTED, read.value.sorted())
    is Read.Refused -> KindResult(kind, AccessBasis.UNREADABLE, emptyList(), "Android would not let this app read it (${read.reason}).")
}

/**
 * Accessibility is read by two routes and the results are joined, so a
 * service hidden from one still shows. If only one route answers, the note
 * says the list may be short.
 */
private fun accessibility(phone: InstalledApps): KindResult {
    val api = phone.accessibilityFromApi()
    val setting = phone.accessibilityFromSetting()
    val kind = AccessKind.ACCESSIBILITY
    return when {
        api is Read.Ok && setting is Read.Ok ->
            KindResult(kind, AccessBasis.GRANTED, (api.value + setting.value).sorted())
        api is Read.Ok ->
            KindResult(kind, AccessBasis.GRANTED, api.value.sorted(), "Only one of two ways of reading this worked, so the list may be short.")
        setting is Read.Ok ->
            KindResult(kind, AccessBasis.GRANTED, setting.value.sorted(), "Only one of two ways of reading this worked, so the list may be short.")
        else ->
            KindResult(kind, AccessBasis.UNREADABLE, emptyList(), "Android would not let this app read it.")
    }
}

/**
 * For an app-op kind: the apps that hold it, when Android reported a mode for
 * every app that asked. If it refused even one, there is no telling who holds
 * it, and the result falls back to every app that asked, labelled as such.
 */
private fun appOpKind(kind: AccessKind, raw: List<RawApp>): KindResult {
    val asking = raw.filter { kind in it.ops }
    val refused = asking.count { it.ops.getValue(kind).mode == null }
    if (refused > 0) {
        return KindResult(
            kind, AccessBasis.REQUESTED, asking.map { it.packageName }.sorted(),
            "Android would not say which of these apps are allowed. They are the apps that have asked for it.",
        )
    }
    val holding = asking.filter {
        val op = it.ops.getValue(kind)
        appOpGrantsAccess(op.mode!!, op.permissionGranted)
    }
    return KindResult(kind, AccessBasis.GRANTED, holding.map { it.packageName }.sorted())
}

/** One app the phone will name to the server: it holds high-risk access or is not from Play. */
data class RiskyApp(
    val packageName: String,
    val access: List<String>,
    val accessBasis: String?,
    val source: String,
)

/**
 * The apps a check-in names (docs/ARCHITECTURE.md section 5.1). Everything
 * else stays on the phone; only its count is sent.
 *
 * A preinstalled app is named only if it holds access. The server treats the
 * first report as a baseline, so the many that come with the phone raise no
 * alert; one that gains access later does.
 *
 * An entry has one basis, so if any of an app's kinds is only "requested",
 * the whole entry says "requested".
 */
fun riskyApps(snapshot: AuditSnapshot): List<RiskyApp> {
    val access = mutableMapOf<String, MutableList<String>>()
    val requested = mutableSetOf<String>()
    for (result in snapshot.kinds) {
        for (pkg in result.packages) {
            access.getOrPut(pkg) { mutableListOf() } += result.kind.wire
            if (result.basis == AccessBasis.REQUESTED) requested += pkg
        }
    }
    return snapshot.apps.values
        .filter { it.source.isOutsidePlay() || it.packageName in access }
        .sortedBy { it.packageName }
        .map { app ->
            val kinds = access[app.packageName].orEmpty().sorted()
            RiskyApp(
                packageName = app.packageName,
                access = kinds,
                accessBasis = when {
                    kinds.isEmpty() -> null
                    app.packageName in requested -> AccessBasis.REQUESTED.wire
                    else -> AccessBasis.GRANTED.wire
                },
                source = app.source.wire,
            )
        }
}
