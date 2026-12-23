package dev.homeshield.app.diagnostics.probes

import android.app.KeyguardManager
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import android.security.advancedprotection.AdvancedProtectionManager
import dev.homeshield.app.diagnostics.Probe
import dev.homeshield.app.diagnostics.ProbeResult
import dev.homeshield.app.diagnostics.ProbeStatus
import dev.homeshield.app.diagnostics.attempt
import java.io.File

/** Basic facts about the build, so results can be read in context. */
class BuildProbe : Probe {
    override val id = "build"
    override val title = "Device and build"

    override fun run(context: Context): ProbeResult {
        val facts = linkedMapOf(
            "model" to Build.MODEL,
            "android_release" to Build.VERSION.RELEASE,
            "sdk_int" to Build.VERSION.SDK_INT.toString(),
            "sdk_int_full" to attempt { if (Build.VERSION.SDK_INT >= 36) Build.VERSION.SDK_INT_FULL else "n/a" },
            "security_patch" to Build.VERSION.SECURITY_PATCH,
            "build_tags" to (Build.TAGS ?: "null"),
        )
        return ProbeResult(id, title, ProbeStatus.INFO, "${Build.MODEL}, Android ${Build.VERSION.RELEASE}, patch ${Build.VERSION.SECURITY_PATCH}", facts)
    }
}

/** Probe 2: can a sideloaded app read Advanced Protection state? */
class AdvancedProtectionProbe : Probe {
    override val id = "advanced_protection"
    override val title = "Advanced Protection state"

    override fun run(context: Context): ProbeResult {
        val granted = context.checkSelfPermission(PERMISSION) == PackageManager.PERMISSION_GRANTED
        val facts = linkedMapOf("permission_granted" to granted.toString())
        if (Build.VERSION.SDK_INT < 36) {
            return ProbeResult(id, title, ProbeStatus.INFO, "Needs Android 16 or later.", facts)
        }
        // Not caught here on purpose: guard() reports a SecurityException as BLOCKED.
        val manager = context.getSystemService(AdvancedProtectionManager::class.java)
        if (manager == null) {
            facts["manager"] = "null"
            return ProbeResult(id, title, ProbeStatus.BLOCKED, "The system service is not available on this device.", facts)
        }
        val enabled = manager.isAdvancedProtectionEnabled
        facts["enabled"] = enabled.toString()
        return ProbeResult(
            id, title, ProbeStatus.WORKS,
            if (enabled) "Readable. Advanced Protection is ON." else "Readable. Advanced Protection is OFF.",
            facts,
        )
    }

    private companion object {
        const val PERMISSION = "android.permission.QUERY_ADVANCED_PROTECTION_MODE"
    }
}

/** Lock screen presence and strength bucket. */
class LockScreenProbe : Probe {
    override val id = "lock_screen"
    override val title = "Lock screen"

    override fun run(context: Context): ProbeResult {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
        val secure = attempt { keyguard.isDeviceSecure }
        val complexity = attempt {
            when (val c = dpm.passwordComplexity) {
                DevicePolicyManager.PASSWORD_COMPLEXITY_NONE -> "NONE"
                DevicePolicyManager.PASSWORD_COMPLEXITY_LOW -> "LOW"
                DevicePolicyManager.PASSWORD_COMPLEXITY_MEDIUM -> "MEDIUM"
                DevicePolicyManager.PASSWORD_COMPLEXITY_HIGH -> "HIGH"
                else -> "UNKNOWN($c)"
            }
        }
        val facts = linkedMapOf("device_secure" to secure, "password_complexity" to complexity)
        val blocked = secure.startsWith("!") || complexity.startsWith("!")
        return ProbeResult(
            id, title,
            if (blocked) ProbeStatus.BLOCKED else ProbeStatus.WORKS,
            "Secure lock: $secure. Strength bucket: $complexity.",
            facts,
        )
    }
}

/** Probe 6: which settings keys can a normal app read? */
class SettingsKeysProbe : Probe {
    override val id = "settings_keys"
    override val title = "Readable settings"

    override fun run(context: Context): ProbeResult {
        val cr = context.contentResolver
        val facts = linkedMapOf<String, String>()

        fun global(key: String, mask: (String) -> String = { it }) {
            facts["global.$key"] = attempt { Settings.Global.getString(cr, key)?.let(mask) }
        }

        fun secure(key: String, mask: (String) -> String = { it }) {
            facts["secure.$key"] = attempt { Settings.Secure.getString(cr, key)?.let(mask) }
        }

        // Only whether a value is set, or how many entries it has, is exported.
        val presence: (String) -> String = { if (it.isBlank()) "empty" else "set" }
        val count: (String) -> String = { v -> "${v.split(':').count { it.isNotBlank() }} entries" }

        global("development_settings_enabled")
        global("adb_enabled")
        global("adb_wifi_enabled")
        global("private_dns_mode")
        global("private_dns_specifier", presence)
        global("package_verifier_user_consent")
        secure("always_on_vpn_lockdown")
        secure("always_on_vpn_app", presence)
        secure("enabled_accessibility_services", count)
        secure("enabled_notification_listeners", count)

        val refused = facts.filterValues { it.startsWith("!") }.keys
        val summary =
            if (refused.isEmpty()) "All ${facts.size} keys readable."
            else "${facts.size - refused.size} of ${facts.size} readable. Refused: ${refused.joinToString()}."
        // "always_on_vpn_app" is expected to be refused; anything else refused matters.
        val unexpected = refused - "secure.always_on_vpn_app"
        return ProbeResult(id, title, if (unexpected.isEmpty()) ProbeStatus.WORKS else ProbeStatus.BLOCKED, summary, facts)
    }
}

/** Heuristic root indicators. Weak evidence by design; see the threat model. */
class RootIndicatorsProbe : Probe {
    override val id = "root_indicators"
    override val title = "Root indicators"

    override fun run(context: Context): ProbeResult {
        val suFound = SU_PATHS.count { attempt { File(it).exists() } == "true" }
        val testKeys = Build.TAGS?.contains("test-keys") == true
        val facts = linkedMapOf("su_paths_found" to suFound.toString(), "test_keys_build" to testKeys.toString())
        val clean = suFound == 0 && !testKeys
        return ProbeResult(
            id, title, ProbeStatus.INFO,
            if (clean) "No indicators found. This does not prove the phone is unmodified." else "Indicators present.",
            facts,
        )
    }

    private companion object {
        val SU_PATHS = listOf(
            "/system/bin/su", "/system/xbin/su", "/sbin/su", "/su/bin/su",
            "/system/app/Superuser.apk", "/data/local/xbin/su", "/data/local/bin/su",
        )
    }
}
