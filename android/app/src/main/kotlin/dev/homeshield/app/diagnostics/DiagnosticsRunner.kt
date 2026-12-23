package dev.homeshield.app.diagnostics

import android.content.Context
import dev.homeshield.app.diagnostics.probes.AccessibilityProbe
import dev.homeshield.app.diagnostics.probes.AdvancedProtectionProbe
import dev.homeshield.app.diagnostics.probes.AppOpsProbe
import dev.homeshield.app.diagnostics.probes.BuildProbe
import dev.homeshield.app.diagnostics.probes.DeviceAdminsProbe
import dev.homeshield.app.diagnostics.probes.HeartbeatProbe
import dev.homeshield.app.diagnostics.probes.KeystoreProbe
import dev.homeshield.app.diagnostics.probes.LockScreenProbe
import dev.homeshield.app.diagnostics.probes.NetworkProbe
import dev.homeshield.app.diagnostics.probes.NotificationListenersProbe
import dev.homeshield.app.diagnostics.probes.PackagesProbe
import dev.homeshield.app.diagnostics.probes.RootIndicatorsProbe
import dev.homeshield.app.diagnostics.probes.SettingsKeysProbe
import dev.homeshield.app.diagnostics.probes.TunnelReachProbe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Runs every probe in a fixed order, off the main thread. */
object DiagnosticsRunner {
    val probes: List<Probe> = listOf(
        BuildProbe(),
        AdvancedProtectionProbe(),
        LockScreenProbe(),
        SettingsKeysProbe(),
        NetworkProbe(),
        TunnelReachProbe(),
        PackagesProbe(),
        DeviceAdminsProbe(),
        AccessibilityProbe(),
        NotificationListenersProbe(),
        AppOpsProbe(),
        KeystoreProbe(),
        RootIndicatorsProbe(),
        HeartbeatProbe(),
    )

    suspend fun runAll(context: Context, onResult: (ProbeResult) -> Unit = {}): List<ProbeResult> =
        withContext(Dispatchers.IO) {
            probes.map { probe ->
                guard(probe.id, probe.title) { probe.run(context) }.also(onResult)
            }
        }
}
