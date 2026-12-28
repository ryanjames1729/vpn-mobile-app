package dev.homeshield.app.posture

import android.Manifest
import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.Settings
import android.security.advancedprotection.AdvancedProtectionManager
import dev.homeshield.app.device.Read
import java.io.File
import java.time.LocalDate

/**
 * Reads the real phone. Uses only calls that the milestone 3 device probe
 * showed to work for a normal app on the owner's phone (docs/VERIFICATION.md,
 * "Device probe results").
 */
class AndroidPhoneState(private val context: Context) : PhoneState {

    /** Any exception becomes a refusal. Only the exception's class is kept: messages can carry device details. */
    private inline fun <T> read(block: () -> T): Read<T> =
        try {
            Read.Ok(block())
        } catch (e: Exception) {
            Read.Refused(e.javaClass.simpleName)
        }

    override fun deviceSecure(): Read<Boolean> = read {
        context.getSystemService(KeyguardManager::class.java).isDeviceSecure
    }

    override fun lockComplexity(): Read<LockComplexity> {
        val raw = read { context.getSystemService(DevicePolicyManager::class.java).passwordComplexity }
        return when (raw) {
            is Read.Refused -> raw
            is Read.Ok -> when (raw.value) {
                DevicePolicyManager.PASSWORD_COMPLEXITY_NONE -> Read.Ok(LockComplexity.NONE)
                DevicePolicyManager.PASSWORD_COMPLEXITY_LOW -> Read.Ok(LockComplexity.LOW)
                DevicePolicyManager.PASSWORD_COMPLEXITY_MEDIUM -> Read.Ok(LockComplexity.MEDIUM)
                DevicePolicyManager.PASSWORD_COMPLEXITY_HIGH -> Read.Ok(LockComplexity.HIGH)
                else -> Read.Refused("unrecognised strength value")
            }
        }
    }

    override fun vpn(): Read<VpnState> {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        fun seen(network: Network): SeenNetwork? = cm.getNetworkCapabilities(network)?.let {
            SeenNetwork(
                vpn = it.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
                internet = it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            )
        }
        return read {
            val activeNetwork = cm.activeNetwork
            val active = if (activeNetwork == null) {
                null
            } else {
                // Null here means the network went away between the two calls.
                seen(activeNetwork) ?: return Read.Refused("the connection changed while it was being read")
            }
            // Asked only when this app has no connection: is that because the phone has none,
            // or because Android is holding traffic while the tunnel is down?
            @Suppress("DEPRECATION") // there is no other way to ask without waiting for a callback
            val all = if (active == null) cm.allNetworks.mapNotNull(::seen) else emptyList()
            vpnStateOf(active, all)
        }
    }

    override fun globalSetting(key: String): Read<String?> = read {
        Settings.Global.getString(context.contentResolver, key)
    }

    override fun secureSetting(key: String): Read<String?> = read {
        Settings.Secure.getString(context.contentResolver, key)
    }

    override fun securityPatch(): Read<String> = Read.Ok(Build.VERSION.SECURITY_PATCH)

    override fun advancedProtection(): Read<Boolean> {
        if (Build.VERSION.SDK_INT < 36) return Read.Refused("needs Android 16 or later")
        val manager = read { context.getSystemService(AdvancedProtectionManager::class.java) }
        return when (manager) {
            is Read.Refused -> manager
            is Read.Ok -> {
                val service = manager.value ?: return Read.Refused("not available on this device")
                read { service.isAdvancedProtectionEnabled }
            }
        }
    }

    @Suppress("DEPRECATION") // checkOpNoThrow(String, int, String) is the call the device probe tested.
    override fun installRequesters(): Read<List<InstallRequester>> = read {
        val pm = context.packageManager
        val appOps = context.getSystemService(AppOpsManager::class.java)
        val packages = pm.getInstalledPackages(
            PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong()),
        )
        packages.mapNotNull { pkg ->
            val requested = pkg.requestedPermissions ?: return@mapNotNull null
            val index = requested.indexOf(Manifest.permission.REQUEST_INSTALL_PACKAGES)
            if (index < 0) return@mapNotNull null
            // An app without application info cannot be asked about. Failing
            // the whole read is safer than leaving the app out and passing.
            val app = pkg.applicationInfo ?: error("no application info")
            val flags = pkg.requestedPermissionsFlags
            val granted = flags != null && index < flags.size &&
                (flags[index] and PackageInfo.REQUESTED_PERMISSION_GRANTED) != 0
            InstallRequester(
                label = pm.getApplicationLabel(app).toString(),
                packageName = pkg.packageName,
                // Throws SecurityException if Android refuses, which fails the whole read.
                mode = appOps.checkOpNoThrow(OP_INSTALL, app.uid, pkg.packageName),
                permissionGranted = granted,
            )
        }
    }

    override fun rootIndicators(): Read<RootIndicators> = read {
        RootIndicators(
            suBinaries = SU_PATHS.count { File(it).exists() },
            testKeysBuild = Build.TAGS?.contains("test-keys") == true,
        )
    }

    override fun today(): LocalDate = LocalDate.now()

    private companion object {
        const val OP_INSTALL = "android:request_install_packages"

        val SU_PATHS = listOf(
            "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
            "/system/app/Superuser.apk", "/data/local/xbin/su", "/data/local/bin/su",
        )
    }
}
