package dev.homeshield.app.ui

import android.app.Application
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.homeshield.app.audit.AccessBasis
import dev.homeshield.app.audit.AndroidInstalledApps
import dev.homeshield.app.audit.AuditSnapshot
import dev.homeshield.app.audit.NewAppCheck
import dev.homeshield.app.audit.buildAudit
import dev.homeshield.app.device.Read
import dev.homeshield.app.notify.Notifications
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class AuditUiState(
    val running: Boolean = false,
    val snapshot: AuditSnapshot? = null,
    /** Set when the list of apps itself could not be read. */
    val unreadable: String? = null,
    val checkedAtMillis: Long? = null,
    val notificationsAllowed: Boolean = true,
)

private const val LOG_TAG = "homeshield"

class AuditViewModel(application: Application) : AndroidViewModel(application) {
    var state by mutableStateOf(AuditUiState())
        private set

    /** Set when a refresh is asked for during a run, so a change made meanwhile is not missed. */
    private var runAgain = false

    /** Called when the app comes to the front and whenever Android reports an app added or removed. */
    fun refresh() {
        if (state.running) {
            runAgain = true
            return
        }
        state = state.copy(running = true)
        viewModelScope.launch {
            do {
                runAgain = false
                val read = withContext(Dispatchers.IO) {
                    // First, so an app installed a moment ago is announced before it is listed.
                    NewAppCheck.run(getApplication())
                    buildAudit(AndroidInstalledApps(getApplication()))
                }
                state = when (read) {
                    is Read.Ok -> state.copy(snapshot = read.value, unreadable = null)
                    is Read.Refused -> state.copy(snapshot = null, unreadable = read.reason)
                }.copy(
                    checkedAtMillis = System.currentTimeMillis(),
                    notificationsAllowed = Notifications.allowed(getApplication()),
                )
                Log.i(LOG_TAG, auditLogLine(read))
            } while (runAgain)
            state = state.copy(running = false)
        }
    }
}

/** Counts only, so it is safe for the system log. The emulator test in CI waits for it. */
internal fun auditLogLine(read: Read<AuditSnapshot>): String = when (read) {
    is Read.Refused -> "audit finished unreadable"
    is Read.Ok -> {
        val snapshot = read.value
        val kinds = snapshot.kinds.joinToString(",") {
            "${it.kind.wire}=" + if (it.basis == AccessBasis.UNREADABLE) "?" else it.packages.size.toString()
        }
        "audit finished apps=${snapshot.total} outside_play=${snapshot.outsidePlay.size} access=[$kinds]"
    }
}
