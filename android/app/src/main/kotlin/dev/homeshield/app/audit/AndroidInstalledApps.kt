package dev.homeshield.app.audit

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
import dev.homeshield.app.device.Read

/**
 * Reads the real phone. Uses the calls that the milestone 3 device probe
 * tried on the owner's phone (docs/VERIFICATION.md, "Device probe results").
 */
class AndroidInstalledApps(private val context: Context) : InstalledApps {

    private data class OpSpec(val kind: AccessKind, val permission: String, val op: String)

    private val specs = listOf(
        OpSpec(AccessKind.OVERLAY, Manifest.permission.SYSTEM_ALERT_WINDOW, AppOpsManager.OPSTR_SYSTEM_ALERT_WINDOW),
        OpSpec(AccessKind.USAGE_ACCESS, Manifest.permission.PACKAGE_USAGE_STATS, AppOpsManager.OPSTR_GET_USAGE_STATS),
        OpSpec(AccessKind.ALL_FILES, Manifest.permission.MANAGE_EXTERNAL_STORAGE, "android:manage_external_storage"),
        OpSpec(AccessKind.INSTALL_PACKAGES, Manifest.permission.REQUEST_INSTALL_PACKAGES, "android:request_install_packages"),
    )

    /** Any exception becomes a refusal. Only the exception's class is kept: messages can carry device details. */
    private inline fun <T> read(block: () -> T): Read<T> =
        try {
            Read.Ok(block())
        } catch (e: Exception) {
            Read.Refused(e.javaClass.simpleName)
        }

    @Suppress("DEPRECATION") // checkOpNoThrow(String, int, String) is the call the device probe tested.
    override fun apps(): Read<List<RawApp>> = read {
        val pm = context.packageManager
        val appOps = context.getSystemService(AppOpsManager::class.java)
        val labels = mutableMapOf<String, String?>()

        fun labelOf(packageName: String): String? = labels.getOrPut(packageName) {
            try {
                pm.getApplicationLabel(pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))).toString()
            } catch (e: PackageManager.NameNotFoundException) {
                null
            }
        }

        pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong())).map { pkg ->
            val app = pkg.applicationInfo
            val requested = pkg.requestedPermissions.orEmpty()
            val flags = pkg.requestedPermissionsFlags

            val ops = buildMap {
                for (spec in specs) {
                    val index = requested.indexOf(spec.permission)
                    if (index < 0) continue
                    val granted = flags != null && index < flags.size &&
                        (flags[index] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
                    // A refusal for one app is kept as "no mode", so the audit
                    // can say that this kind could not be read in full.
                    val mode = if (app == null) null else try {
                        appOps.checkOpNoThrow(spec.op, app.uid, pkg.packageName)
                    } catch (e: SecurityException) {
                        null
                    }
                    put(spec.kind, OpReading(mode, granted))
                }
            }

            val install = try {
                val info = pm.getInstallSourceInfo(pkg.packageName)
                RawInstall(
                    installer = info.installingPackageName,
                    installerLabel = info.installingPackageName?.let(::labelOf),
                    initiator = info.initiatingPackageName,
                    packageSource = info.packageSource,
                )
            } catch (e: Exception) {
                null
            }

            RawApp(
                packageName = pkg.packageName,
                label = app?.let { pm.getApplicationLabel(it).toString() } ?: pkg.packageName,
                isSystem = ((app?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM) != 0,
                firstInstalledMillis = pkg.firstInstallTime,
                install = install,
                ops = ops,
            )
        }
    }

    override fun accessibilityFromApi(): Read<Set<String>> = read {
        context.getSystemService(AccessibilityManager::class.java)
            .getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .orEmpty()
            .mapNotNull { it.resolveInfo?.serviceInfo?.packageName }
            .toSet()
    }

    override fun accessibilityFromSetting(): Read<Set<String>> = read {
        packagesOfComponents(
            Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
        )
    }

    override fun deviceAdmins(): Read<Set<String>> = read {
        context.getSystemService(DevicePolicyManager::class.java)
            .activeAdmins.orEmpty().map { it.packageName }.toSet()
    }

    override fun notificationListeners(): Read<Set<String>> = read {
        NotificationManagerCompat.getEnabledListenerPackages(context).toSet()
    }

    /** Only the package names, for the new-app check. Cheaper than [apps]. */
    fun packageNames(): Read<Set<String>> = read {
        context.packageManager.getInstalledPackages(PackageManager.PackageInfoFlags.of(0))
            .map { it.packageName }.toSet()
    }
}
