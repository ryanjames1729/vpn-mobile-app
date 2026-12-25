package dev.homeshield.app.ui

import android.app.Application
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.homeshield.app.checkin.CheckIn
import dev.homeshield.app.checkin.describeEnrollment
import dev.homeshield.app.data.CheckInHistory
import dev.homeshield.app.data.Enrolled
import dev.homeshield.app.data.ServerStore
import dev.homeshield.app.enroll.Enrollment
import dev.homeshield.app.enroll.EnrollmentWindow
import dev.homeshield.app.net.CallOutcome
import dev.homeshield.app.notify.Notifications
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the Server screen is doing right now. */
enum class ServerBusy { NO, ENROLLING, CHECKING_IN }

data class ServerUiState(
    val enrolled: Enrolled? = null,
    val history: CheckInHistory? = null,
    val window: EnrollmentWindow.State = EnrollmentWindow.State.Idle,
    /** Seconds until the open window, or the waiting link, lapses. */
    val secondsLeft: Long = 0,
    val busy: ServerBusy = ServerBusy.NO,
    /** One thing to tell the owner: why a link was ignored, or how an enrollment ended. */
    val message: String? = null,
    val notificationsAllowed: Boolean = true,
)

class ServerViewModel(application: Application) : AndroidViewModel(application) {
    var state by mutableStateOf(ServerUiState())
        private set

    private val store = ServerStore(application)
    private val window get() = Enrollment.window(getApplication())

    /** Cheap: reads stored values and the clock. Called on return to the app and once a second while a window is open. */
    fun refresh() {
        val current = window.state()
        val until = when (current) {
            is EnrollmentWindow.State.Armed -> current.untilMillis
            is EnrollmentWindow.State.Pending -> current.untilMillis
            EnrollmentWindow.State.Idle -> 0
        }
        // A link that arrived through the link activity leaves its message here; show it once.
        val arrived = Enrollment.linkMessage?.also { Enrollment.linkMessage = null }
        state = state.copy(
            enrolled = store.enrolled(),
            history = store.history(),
            window = current,
            secondsLeft = ((until - SystemClock.elapsedRealtime()) / 1000).coerceAtLeast(0),
            message = arrived ?: state.message,
            notificationsAllowed = Notifications.allowed(getApplication()),
        )
    }

    fun arm() {
        window.arm()
        state = state.copy(message = null)
        refresh()
    }

    fun paste(text: String) {
        Enrollment.offer(getApplication(), text)
        refresh()
    }

    fun cancel() {
        window.cancel()
        state = state.copy(message = null)
        refresh()
    }

    /** The owner compared the fingerprint and confirmed. */
    fun confirm() {
        if (state.busy != ServerBusy.NO) return
        val link = window.take() ?: return refresh()
        state = state.copy(busy = ServerBusy.ENROLLING, message = null)
        viewModelScope.launch {
            val outcome = withContext(Dispatchers.IO) { Enrollment.enroll(getApplication(), link) }
            state = state.copy(
                busy = ServerBusy.NO,
                message = if (outcome is CallOutcome.Accepted) null else describeEnrollment(outcome),
            )
            refresh()
        }
    }

    fun checkInNow() {
        if (state.busy != ServerBusy.NO) return
        state = state.copy(busy = ServerBusy.CHECKING_IN, message = null)
        viewModelScope.launch {
            withContext(Dispatchers.IO) { CheckIn.run(getApplication()) }
            state = state.copy(busy = ServerBusy.NO)
            refresh()
        }
    }

    fun reset() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { Enrollment.reset(getApplication()) }
            state = state.copy(message = "The enrollment was removed from this phone. Remember to revoke the old device on the server.")
            refresh()
        }
    }

    fun dismissMessage() {
        state = state.copy(message = null)
    }
}
