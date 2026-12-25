package dev.homeshield.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import dev.homeshield.app.ui.AppScreen
import dev.homeshield.app.ui.DiagnosticsViewModel
import dev.homeshield.app.ui.HomeshieldTheme
import dev.homeshield.app.ui.PostureViewModel
import dev.homeshield.app.ui.openSettings

class MainActivity : ComponentActivity() {
    private val posture: PostureViewModel by viewModels()
    private val diagnostics: DiagnosticsViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            HomeshieldTheme {
                AppScreen(
                    posture = posture.state,
                    onRefreshPosture = posture::refresh,
                    onOpenSettings = { link -> openSettings(this, link) },
                    diagnostics = diagnostics.state,
                    versionName = BuildConfig.VERSION_NAME,
                    onRunDiagnostics = diagnostics::run,
                    onShareDiagnostics = ::shareReport,
                    onCopyDiagnostics = ::copyReport,
                )
            }
        }
    }

    /**
     * Runs on every return to the app, so a setting changed in Settings shows
     * up as soon as the owner comes back.
     */
    override fun onResume() {
        super.onResume()
        posture.refresh()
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
