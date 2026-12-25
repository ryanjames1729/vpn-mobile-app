package dev.homeshield.app.ui

import android.app.Application
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.homeshield.app.posture.AndroidPhoneState
import dev.homeshield.app.posture.PostureReport
import dev.homeshield.app.posture.PostureRunner
import dev.homeshield.app.posture.finishedLogLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class PostureUiState(
    val running: Boolean = false,
    val report: PostureReport? = null,
    val checkedAtMillis: Long? = null,
)

private const val LOG_TAG = "homeshield"

class PostureViewModel(application: Application) : AndroidViewModel(application) {
    var state by mutableStateOf(PostureUiState())
        private set

    /** Set when a refresh is asked for during a run, so a change made meanwhile is not missed. */
    private var runAgain = false

    /** Called every time the screen comes to the front, including on return from Settings. */
    fun refresh() {
        if (state.running) {
            runAgain = true
            return
        }
        state = state.copy(running = true)
        viewModelScope.launch {
            do {
                runAgain = false
                val report = withContext(Dispatchers.IO) {
                    PostureRunner.run(AndroidPhoneState(getApplication()))
                }
                state = state.copy(report = report, checkedAtMillis = System.currentTimeMillis())
                Log.i(LOG_TAG, finishedLogLine(report))
            } while (runAgain)
            state = state.copy(running = false)
        }
    }
}
