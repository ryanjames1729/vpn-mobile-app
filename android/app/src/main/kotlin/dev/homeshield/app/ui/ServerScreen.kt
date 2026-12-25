package dev.homeshield.app.ui

import android.text.format.DateFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.homeshield.app.data.CheckInHistory
import dev.homeshield.app.data.Enrolled
import dev.homeshield.app.enroll.EnrollLink
import dev.homeshield.app.enroll.EnrollmentWindow
import dev.homeshield.app.enroll.fingerprintOf
import kotlinx.coroutines.delay
import java.util.Date

@Composable
fun ServerScreen(
    state: ServerUiState,
    onRefresh: () -> Unit,
    onArm: () -> Unit,
    onPaste: (String) -> Unit,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
    onCheckInNow: () -> Unit,
    onReset: () -> Unit,
    onDismissMessage: () -> Unit,
    modifier: Modifier = Modifier,
) {
    // While a window is open, count it down and notice a link that arrived from the camera.
    val waiting = state.window != EnrollmentWindow.State.Idle
    LaunchedEffect(waiting) {
        while (waiting) {
            delay(1000)
            onRefresh()
        }
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        state.message?.let { message ->
            item(key = "message") { MessageCard(message, onDismissMessage) }
        }
        val enrolled = state.enrolled
        val window = state.window
        when {
            state.busy == ServerBusy.ENROLLING -> item(key = "enrolling") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Creating this phone's key and contacting the server\u2026", style = MaterialTheme.typography.bodyLarge)
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            enrolled != null -> {
                item(key = "enrolled") { EnrolledCard(enrolled) }
                item(key = "checkins") { CheckInCard(state.history, state.busy == ServerBusy.CHECKING_IN, onCheckInNow) }
                if (!state.notificationsAllowed) {
                    item(key = "notifications") {
                        InfoCard(
                            "Notifications are off",
                            "homeshield cannot warn you on this phone when the VPN drops or reports stop reaching the server. " +
                                "Allow notifications on the Apps tab.",
                        )
                    }
                }
                item(key = "reset") { ResetRow(onReset) }
            }
            window is EnrollmentWindow.State.Pending -> item(key = "confirm") { ConfirmCard(window.link, state.secondsLeft, onConfirm, onCancel) }
            window is EnrollmentWindow.State.Armed -> item(key = "armed") { ArmedCard(state.secondsLeft, onPaste, onCancel) }
            else -> item(key = "start") { StartCard(onArm) }
        }
        item(key = "limits") {
            Text(
                "The server only learns what this app reports, and this app runs on the phone it is checking. " +
                    "A phone that has been taken over completely could report that all is well.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun MessageCard(message: String, onDismiss: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 4.dp)) {
            Text(message, style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = onDismiss, contentPadding = PaddingValues(0.dp)) { Text("Dismiss") }
        }
    }
}

@Composable
private fun InfoCard(title: String, text: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun StartCard(onArm: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Not enrolled", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            Text(
                "This phone is not reporting to a server. Once enrolled, it sends its posture and the apps worth a look " +
                    "to your homeshield server, which alerts you when something changes.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Text("1. Connect the WireGuard tunnel.", style = MaterialTheme.typography.bodyMedium)
            Text("2. On the server, run enroll.sh with a name for this phone. It prints a fingerprint and a QR code.", style = MaterialTheme.typography.bodyMedium)
            Text("3. Tap Enroll, then scan the QR code with the camera app within 5 minutes.", style = MaterialTheme.typography.bodyMedium)
            Button(onClick = onArm) { Text("Enroll") }
        }
    }
}

internal fun timeLeft(seconds: Long): String =
    if (seconds >= 60) "${seconds / 60} min ${seconds % 60} s" else "$seconds s"

@Composable
private fun ArmedCard(secondsLeft: Long, onPaste: (String) -> Unit, onCancel: () -> Unit) {
    // Not saved across a restart of the app on purpose: the link holds a one-time code.
    var pasted by remember { mutableStateOf("") }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Waiting for the enrollment link", style = MaterialTheme.typography.titleLarge)
            Text(
                "Scan the QR code from enroll.sh with the camera app and open the link it shows. " +
                    "Links are accepted for ${timeLeft(secondsLeft)} more.",
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedTextField(
                value = pasted,
                onValueChange = { pasted = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Or paste the link here") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(
                    capitalization = KeyboardCapitalization.None,
                    autoCorrectEnabled = false,
                    // Asks the keyboard not to learn or suggest from what is typed here.
                    keyboardType = KeyboardType.Password,
                ),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = { onPaste(pasted) }, enabled = pasted.isNotBlank()) { Text("Use this link") }
                OutlinedButton(onClick = onCancel) { Text("Cancel") }
            }
        }
    }
}

@Composable
private fun Field(label: String, value: String, mono: Boolean = false) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyLarge, fontFamily = if (mono) FontFamily.Monospace else null)
    }
}

@Composable
private fun ConfirmCard(link: EnrollLink, secondsLeft: Long, onConfirm: () -> Unit, onCancel: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Is this your server?", style = MaterialTheme.typography.titleLarge)
            Field("Server address", link.serverUrl, mono = true)
            Column {
                Text("Fingerprint", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(link.fingerprint, style = MaterialTheme.typography.headlineSmall, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
            }
            Field("This phone will be called", link.name)
            Text(
                "enroll.sh printed a fingerprint above the QR code. Enroll only if it is exactly the one shown here. " +
                    "If it differs, cancel: the link did not come from your server.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = onConfirm) { Text("They match: enroll") }
                OutlinedButton(onClick = onCancel) { Text("Cancel") }
            }
            Text(
                "This link is kept for ${timeLeft(secondsLeft)} more.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun EnrolledCard(enrolled: Enrolled) {
    val context = LocalContext.current
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Enrolled as ${enrolled.name}", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            Field("Server address", enrolled.serverUrl, mono = true)
            Field("Server fingerprint", fingerprintOf(enrolled.pin), mono = true)
            Field("Device ID", enrolled.deviceId, mono = true)
            Field(
                "This phone's key",
                if (enrolled.strongBox) "Held in the phone's security chip (StrongBox)" else "Held in the phone's protected hardware (no StrongBox)",
            )
            Field("Enrolled", whenText(context, enrolled.enrolledAtMillis))
        }
    }
}

private fun whenText(context: android.content.Context, millis: Long): String {
    val date = Date(millis)
    return DateFormat.getMediumDateFormat(context).format(date) + ", " + DateFormat.getTimeFormat(context).format(date)
}

internal fun intervalText(seconds: Long): String = when {
    seconds % 3600 == 0L && seconds >= 3600 -> if (seconds == 3600L) "about every hour" else "about every ${seconds / 3600} hours"
    else -> "about every ${seconds / 60} minutes"
}

@Composable
private fun CheckInCard(history: CheckInHistory?, running: Boolean, onCheckInNow: () -> Unit) {
    val context = LocalContext.current
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Check-ins", style = MaterialTheme.typography.titleMedium)
            Field("Last accepted by the server", history?.lastSuccessMillis?.let { whenText(context, it) } ?: "None yet")
            val attempt = history?.lastAttemptMillis
            if (attempt != null && history.lastAttemptOk.not()) {
                Column {
                    Text("Last attempt failed", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.error)
                    Text(whenText(context, attempt) + ". " + history.lastMessage.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                }
            }
            Text(
                "Sent ${intervalText(history?.intervalSeconds ?: 3600)} while the phone has a connection, and soon after something changes. " +
                    "Android may delay it when the phone is idle.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedButton(onClick = onCheckInNow, enabled = !running) { Text(if (running) "Checking in\u2026" else "Check in now") }
        }
    }
}

@Composable
private fun ResetRow(onReset: () -> Unit) {
    var asking by remember { mutableStateOf(false) }
    TextButton(onClick = { asking = true }) { Text("Reset enrollment") }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text("Reset enrollment?") },
            text = {
                Text(
                    "This deletes this phone's key and what it knows about the server. Reports stop. " +
                        "The server keeps the old device until you revoke it there: run admin.sh devices, then admin.sh revoke with its ID.",
                )
            },
            confirmButton = {
                TextButton(onClick = { asking = false; onReset() }) { Text("Reset") }
            },
            dismissButton = { TextButton(onClick = { asking = false }) { Text("Keep") } },
        )
    }
}
