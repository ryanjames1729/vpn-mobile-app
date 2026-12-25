package dev.homeshield.app.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import dev.homeshield.app.posture.SettingsLink
import kotlinx.coroutines.launch

enum class AppTab(val label: String) {
    POSTURE("Posture"),
    APPS("Apps"),
    SERVER("Server"),
    DIAGNOSTICS("Diagnostics"),
}

/** What the Server screen can ask for. */
class ServerActions(
    val refresh: () -> Unit,
    val arm: () -> Unit,
    val paste: (String) -> Unit,
    val cancel: () -> Unit,
    val confirm: () -> Unit,
    val checkInNow: () -> Unit,
    val reset: () -> Unit,
    val dismissMessage: () -> Unit,
)

/**
 * The app's frame: a title, one tab per screen, and the chosen screen below.
 *
 * [onOpenSettings] returns false when no Settings page could be opened. The
 * path is then shown in a message, so the owner can still find the setting.
 *
 * [requestedTab] is set when something outside the screen, such as a tapped
 * notification, wants a particular tab shown.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppScreen(
    posture: PostureUiState,
    onRefreshPosture: () -> Unit,
    onOpenSettings: (SettingsLink) -> Boolean,
    audit: AuditUiState,
    onRefreshAudit: () -> Unit,
    onAllowNotifications: () -> Unit,
    server: ServerUiState,
    serverActions: ServerActions,
    requestedTab: AppTab?,
    onTabRequestHandled: () -> Unit,
    diagnostics: DiagnosticsState,
    versionName: String,
    onRunDiagnostics: () -> Unit,
    onShareDiagnostics: () -> Unit,
    onCopyDiagnostics: () -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(AppTab.POSTURE) }
    // A tapped notification asks for a tab; show it once and forget the request.
    LaunchedEffect(requestedTab) {
        if (requestedTab != null) {
            tab = requestedTab
            onTabRequestHandled()
        }
    }
    val messages = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val open: (SettingsLink) -> Unit = { link ->
        if (!onOpenSettings(link)) {
            // Long, because it carries a path to read.
            scope.launch {
                messages.showSnackbar("Settings did not open. Go to: ${link.path}", duration = SnackbarDuration.Long)
            }
        }
    }
    Scaffold(
        snackbarHost = { SnackbarHost(messages) },
        topBar = {
            Column {
                TopAppBar(title = { Text("homeshield") })
                PrimaryTabRow(selectedTabIndex = tab.ordinal) {
                    for (entry in AppTab.entries) {
                        Tab(selected = entry == tab, onClick = { tab = entry }, text = { Text(entry.label) })
                    }
                }
            }
        },
    ) { padding ->
        val modifier = Modifier.padding(padding)
        when (tab) {
            AppTab.POSTURE -> PostureScreen(posture, onRefreshPosture, open, modifier)
            AppTab.APPS -> AuditScreen(audit, onRefreshAudit, open, onAllowNotifications, modifier)
            AppTab.SERVER -> ServerScreen(
                state = server,
                onRefresh = serverActions.refresh,
                onArm = serverActions.arm,
                onPaste = serverActions.paste,
                onCancel = serverActions.cancel,
                onConfirm = serverActions.confirm,
                onCheckInNow = serverActions.checkInNow,
                onReset = serverActions.reset,
                onDismissMessage = serverActions.dismissMessage,
                modifier = modifier,
            )
            AppTab.DIAGNOSTICS -> DiagnosticsScreen(
                state = diagnostics,
                versionName = versionName,
                onRun = onRunDiagnostics,
                onShare = onShareDiagnostics,
                onCopy = onCopyDiagnostics,
                modifier = modifier,
            )
        }
    }
}
