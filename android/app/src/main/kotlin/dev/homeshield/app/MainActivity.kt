package dev.homeshield.app

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import dev.homeshield.app.notify.Notifications
import dev.homeshield.app.ui.AppScreen
import dev.homeshield.app.ui.AppTab
import dev.homeshield.app.ui.AuditViewModel
import dev.homeshield.app.ui.DiagnosticsViewModel
import dev.homeshield.app.ui.HomeshieldTheme
import dev.homeshield.app.ui.PostureViewModel
import dev.homeshield.app.ui.ServerActions
import dev.homeshield.app.ui.ServerViewModel
import dev.homeshield.app.ui.openSettings
import dev.homeshield.app.work.AuditWorker

class MainActivity : ComponentActivity() {
    private val posture: PostureViewModel by viewModels()
    private val audit: AuditViewModel by viewModels()
    private val server: ServerViewModel by viewModels()
    private val diagnostics: DiagnosticsViewModel by viewModels()

    /** The tab a tapped notification asked for, until the screen has shown it. */
    private var requestedTab by mutableStateOf<AppTab?>(null)

    /**
     * Android tells a running app when another app is added or removed. The
     * list is read again at once, which also raises the new-app notification
     * without waiting for the background job.
     */
    private val packageChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            audit.refresh()
            // On an enrolled phone, tell the server about it without waiting for the schedule.
            AuditWorker.runOnce(context)
        }
    }

    private val askForNotifications =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            // Android stops showing its prompt after it has been refused. The
            // switch is then only in Settings, so take the owner there.
            if (!granted && !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
                openNotificationSettings()
            }
            audit.refresh()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) requestedTab = tabFrom(intent)
        setContent {
            HomeshieldTheme {
                AppScreen(
                    posture = posture.state,
                    onRefreshPosture = posture::refresh,
                    onOpenSettings = { link -> openSettings(this, link) },
                    audit = audit.state,
                    onRefreshAudit = audit::refresh,
                    onAllowNotifications = { askForNotifications.launch(Manifest.permission.POST_NOTIFICATIONS) },
                    server = server.state,
                    serverActions = ServerActions(
                        refresh = server::refresh,
                        arm = server::arm,
                        paste = server::paste,
                        cancel = server::cancel,
                        confirm = server::confirm,
                        checkInNow = server::checkInNow,
                        reset = server::reset,
                        dismissMessage = server::dismissMessage,
                    ),
                    requestedTab = requestedTab,
                    onTabRequestHandled = { requestedTab = null },
                    diagnostics = diagnostics.state,
                    versionName = BuildConfig.VERSION_NAME,
                    onRunDiagnostics = diagnostics::run,
                    onShareDiagnostics = ::shareReport,
                    onCopyDiagnostics = ::copyReport,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        tabFrom(intent)?.let { requestedTab = it }
    }

    /** Only ever picks a tab. Any app can start this activity, so the extra is trusted with nothing more. */
    private fun tabFrom(intent: Intent?): AppTab? = when (intent?.getStringExtra(Notifications.EXTRA_TAB)) {
        Notifications.TAB_APPS -> AppTab.APPS
        Notifications.TAB_POSTURE -> AppTab.POSTURE
        Notifications.TAB_SERVER -> AppTab.SERVER
        else -> null
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_FULLY_REMOVED)
            addDataScheme("package")
        }
        // Not exported: only Android itself can deliver these to the app.
        ContextCompat.registerReceiver(this, packageChanges, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStop() {
        unregisterReceiver(packageChanges)
        super.onStop()
    }

    /**
     * Runs on every return to the app, so a setting changed in Settings, or
     * an app installed meanwhile, shows up as soon as the owner comes back.
     */
    override fun onResume() {
        super.onResume()
        posture.refresh()
        audit.refresh()
        server.refresh()
        // The background look, once, now: on an enrolled phone a change made
        // while the app was away is reported without waiting for the schedule.
        AuditWorker.runOnce(this)
    }

    private fun openNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        try {
            startActivity(intent)
        } catch (e: Exception) {
            // No such page on this phone. The card on the Apps screen stays, with the same button.
        }
    }

    private fun shareReport() {
        val json = diagnostics.exportJson() ?: return
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "homeshield diagnostics")
            putExtra(Intent.EXTRA_TEXT, json)
        }
        startActivity(Intent.createChooser(send, "Share diagnostics"))
    }

    private fun copyReport() {
        val json = diagnostics.exportJson() ?: return
        getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("homeshield diagnostics", json))
    }
}
