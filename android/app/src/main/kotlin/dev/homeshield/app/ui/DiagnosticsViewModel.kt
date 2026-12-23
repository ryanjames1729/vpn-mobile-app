package dev.homeshield.app.ui

import android.app.Application
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.homeshield.app.BuildConfig
import dev.homeshield.app.diagnostics.DiagnosticsReport
import dev.homeshield.app.diagnostics.DiagnosticsRunner
import dev.homeshield.app.diagnostics.ProbeResult
import dev.homeshield.app.diagnostics.finishedLogLine
import kotlinx.coroutines.launch

data class DiagnosticsState(
    val running: Boolean = false,
    val results: List<ProbeResult> = emptyList(),
    val total: Int = DiagnosticsRunner.probes.size,
    val finishedAtEpochSeconds: Long? = null,
)

private const val LOG_TAG = "homeshield"

class DiagnosticsViewModel(application: Application) : AndroidViewModel(application) {
    var state by mutableStateOf(DiagnosticsState())
        private set

    fun run() {
        if (state.running) return
        state = DiagnosticsState(running = true)
        viewModelScope.launch {
            // Probes run one at a time, so these writes never race. Compose
            // snapshot state may be written from the background thread.
            DiagnosticsRunner.runAll(getApplication()) { result ->
                state = state.copy(results = state.results + result)
            }
            state = state.copy(running = false, finishedAtEpochSeconds = System.currentTimeMillis() / 1000)
            Log.i(LOG_TAG, finishedLogLine(state.results))
        }
    }

    /** The JSON that Share and Copy hand over. Never contains app names. */
    fun exportJson(): String? {
        val finished = state.finishedAtEpochSeconds ?: return null
        return DiagnosticsReport(
            generatedAtEpochSeconds = finished,
            appVersion = BuildConfig.VERSION_NAME,
            results = state.results,
        ).toJson()
    }
}
