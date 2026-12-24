package dev.homeshield.app.diagnostics.probes

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.AppOpsManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.app.NotificationManagerCompat
import dev.homeshield.app.diagnostics.ModeTally
import dev.homeshield.app.diagnostics.Probe
import dev.homeshield.app.diagnostics.ProbeResult
import dev.homeshield.app.diagnostics.ProbeStatus
import dev.homeshield.app.diagnostics.attempt
import dev.homeshield.app.diagnostics.classifyInstallSource
import dev.homeshield.app.diagnostics.isSideloaded

private fun PackageInfo.isSystem(): Boolean =
    ((applicationInfo?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM) != 0

/** Probe 10, and the basis of the whole app audit: package visibility and install sources. */
class PackagesProbe : Probe {
    override val id = "packages"
    override val title = "Installed apps and install source"

    override fun run(context: Context): ProbeResult {
        val pm = context.packageManager
        val packages = pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0))
        val system = packages.count { it.isSystem() }

        val bySource = sortedMapOf<String, Int>()
        val byInstaller = sortedMapOf<String, Int>()
        val sideloaded = mutableListOf<String>()
        var failures = 0

        for (pkg in packages) {
            try {
                val info = pm.getInstallSourceInfo(pkg.packageName)
                val installer = info.installingPackageName
                val source = classifyInstallSource(installer, info.packageSource, pkg.isSystem(), info.initiatingPackageName)
                bySource.merge(source.name, 1, Int::plus)
                byInstaller.merge(installer ?: "(none)", 1, Int::plus)
                if (source.isSideloaded()) {
                    sideloaded += "${pkg.packageName}  [${source.name}]"
                }
            } catch (e: Exception) {
                failures++
            }
        }

        val own = attempt {
            val info = pm.getInstallSourceInfo(context.packageName)
            "installer=${info.installingPackageName} initiator=${info.initiatingPackageName} source=${info.packageSource}"
        }

        val facts = linkedMapOf(
            "visible_total" to packages.size.toString(),
            "visible_system" to system.toString(),
            "visible_user" to (packages.size - system).toString(),
            "install_source_failures" to failures.toString(),
            "by_source" to bySource.entries.joinToString { "${it.key}=${it.value}" },
            // Installer package names are app stores and system installers, not the user's apps.
            "by_installer" to byInstaller.entries.joinToString { "${it.key}=${it.value}" },
            "this_app" to own,
        )
        // A phone has hundreds of packages. Seeing only a handful means visibility is filtered.
        val status = if (packages.size >= 50 && failures == 0) ProbeStatus.WORKS else ProbeStatus.BLOCKED
        return ProbeResult(
            id, title, status,
            "Sees ${packages.size} packages (${packages.size - system} user apps). ${sideloaded.size} not from Play or the system image.",
            facts,
            onDeviceOnly = sideloaded.sorted(),
        )
    }
}

/** Probe 3: does getActiveAdmins() include other apps' admins? */
class DeviceAdminsProbe : Probe {
    override val id = "device_admins"
    override val title = "Active device admins"

    override fun run(context: Context): ProbeResult {
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val admins = dpm.activeAdmins.orEmpty()
        val others = admins.filter { it.packageName != context.packageName }
        val facts = linkedMapOf("count" to admins.size.toString(), "from_other_apps" to others.size.toString())
        return if (others.isNotEmpty()) {
            ProbeResult(
                id, title, ProbeStatus.WORKS,
                "Lists ${others.size} admin(s) belonging to other apps. Compare with Settings.",
                facts, onDeviceOnly = admins.map { it.flattenToShortString() }.sorted(),
            )
        } else {
            ProbeResult(
                id, title, ProbeStatus.INFO,
                "No admins reported. If Settings > Security > Device admin apps shows any enabled, then other apps' admins are hidden from this app.",
                facts,
            )
        }
    }
}

/** Probe 4: does the accessibility API list other apps' enabled services? */
class AccessibilityProbe : Probe {
    override val id = "accessibility_services"
    override val title = "Enabled accessibility services"

    override fun run(context: Context): ProbeResult {
        val am = context.getSystemService(AccessibilityManager::class.java)
        val services = am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).orEmpty()
        val fromSetting = attempt {
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
                .orEmpty().split(':').count { it.isNotBlank() }
        }
        val facts = linkedMapOf("api_count" to services.size.toString(), "setting_count" to fromSetting)
        return if (services.isNotEmpty()) {
            ProbeResult(
                id, title, ProbeStatus.WORKS,
                "Lists ${services.size} enabled service(s). Compare with Settings > Accessibility.",
                facts, onDeviceOnly = services.mapNotNull { it.id }.sorted(),
            )
        } else {
            ProbeResult(
                id, title, ProbeStatus.INFO,
                "None reported. If Settings > Accessibility shows a service switched on, it is hidden from this app.",
                facts,
            )
        }
    }
}

/** Enabled notification listeners, by two routes. */
class NotificationListenersProbe : Probe {
    override val id = "notification_listeners"
    override val title = "Notification listeners"

    override fun run(context: Context): ProbeResult {
        val packages = NotificationManagerCompat.getEnabledListenerPackages(context)
        val raw = attempt {
            Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners")
                .orEmpty().split(':').count { it.isNotBlank() }
        }
        val facts = linkedMapOf("package_count" to packages.size.toString(), "setting_component_count" to raw)
        return ProbeResult(
            id, title,
            if (raw.startsWith("!")) ProbeStatus.BLOCKED else ProbeStatus.WORKS,
            "${packages.size} app(s) have notification access. Compare with Settings > Notifications > Notification read, reply and control.",
            facts, onDeviceOnly = packages.sorted(),
        )
    }
}

/**
 * Probe 5: can this app read whether *other* apps have been granted special
 * access (overlay, usage access, all-files access, install other apps)?
 *
 * If it can, the audit shows "has access". If Android refuses, the audit can
 * only show "requests access".
 */
class AppOpsProbe : Probe {
    override val id = "app_ops"
    override val title = "Special access held by other apps"

    private data class Spec(val key: String, val permission: String, val op: String, val settingsName: String)

    private val specs = listOf(
        Spec("overlay", Manifest.permission.SYSTEM_ALERT_WINDOW, AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW, "Display over other apps"),
        Spec("usage_access", Manifest.permission.PACKAGE_USAGE_STATS, AppOpsManager.OPSTR_GET_USAGE_STATS, "Usage access"),
        Spec("all_files", Manifest.permission.MANAGE_EXTERNAL_STORAGE, "android:manage_external_storage", "All files access"),
        Spec("install_packages", Manifest.permission.REQUEST_INSTALL_PACKAGES, "android:request_install_packages", "Install unknown apps"),
    )

    @Suppress("DEPRECATION") // checkOpNoThrow(String, int, String) is the call under test.
    override fun run(context: Context): ProbeResult {
        val pm = context.packageManager
        val appOps = context.getSystemService(AppOpsManager::class.java)
        val packages = pm.getInstalledPackages(
            PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()),
        )

        val facts = linkedMapOf<String, String>()
        val onDevice = mutableListOf<String>()
        var anyBlocked = false
        var allClean = true

        for (spec in specs) {
            val tally = ModeTally()
            val allowed = mutableListOf<String>()
            var requesting = 0
            var grantedFlag = 0
            var firstRefusal: String? = null

            for (pkg in packages) {
                val requested = pkg.requestedPermissions ?: continue
                val index = requested.indexOf(spec.permission)
                if (index < 0 || pkg.packageName == context.packageName) continue
                val uid = pkg.applicationInfo?.uid ?: continue
                requesting++
                val flags = pkg.requestedPermissionsFlags
                if (flags != null && index < flags.size && (flags[index] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0) {
                    grantedFlag++
                }
                try {
                    val mode = appOps.checkOpNoThrow(spec.op, uid, pkg.packageName)
                    tally.record(mode)
                    if (mode == AppOpsManager.MODE_ALLOWED) allowed += pkg.packageName
                } catch (e: Exception) {
                    tally.recordException(e)
                    if (firstRefusal == null) firstRefusal = "${e.javaClass.simpleName}: ${e.message?.take(120)}"
                }
            }

            facts["${spec.key}.requesting"] = requesting.toString()
            facts["${spec.key}.modes"] = tally.format()
            facts["${spec.key}.granted_flag"] = grantedFlag.toString()
            firstRefusal?.let { facts["${spec.key}.first_refusal"] = it }
            if (tally.fullyBlocked) anyBlocked = true
            if (!tally.clean) allClean = false
            onDevice += "${spec.settingsName}: " + if (allowed.isEmpty()) "(none allowed)" else allowed.sorted().joinToString()
        }

        val (status, summary) = when {
            anyBlocked -> ProbeStatus.BLOCKED to "Android refused to report other apps' access. The audit will show \"requests access\" only."
            allClean -> ProbeStatus.WORKS to "Readable without refusal. Compare each list below with Settings > Apps > Special app access to confirm it is accurate."
            else -> ProbeStatus.ERROR to "Mixed results. Some calls were refused or failed."
        }
        return ProbeResult(id, title, status, summary, facts, onDeviceOnly = onDevice)
    }
}
