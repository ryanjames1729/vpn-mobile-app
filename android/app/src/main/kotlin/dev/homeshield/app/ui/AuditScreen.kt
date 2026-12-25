package dev.homeshield.app.ui

import android.text.format.DateFormat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.homeshield.app.audit.AccessBasis
import dev.homeshield.app.audit.AccessKind
import dev.homeshield.app.audit.AuditSnapshot
import dev.homeshield.app.audit.AuditedApp
import dev.homeshield.app.audit.InstallSource
import dev.homeshield.app.audit.KindResult
import dev.homeshield.app.audit.describeSource
import dev.homeshield.app.audit.isSideloaded
import dev.homeshield.app.posture.SettingsLink
import dev.homeshield.app.posture.SettingsLinks
import java.util.Date

/** How far back "recently installed" reaches. */
const val RECENT_DAYS = 7

@Composable
fun AuditScreen(
    state: AuditUiState,
    onRefresh: () -> Unit,
    onOpenSettings: (SettingsLink) -> Unit,
    onAllowNotifications: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val snapshot = state.snapshot
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (snapshot == null) {
            item {
                if (state.unreadable != null) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("The list of apps could not be read (${state.unreadable}).", style = MaterialTheme.typography.bodyLarge)
                        OutlinedButton(onClick = onRefresh, enabled = !state.running) { Text("Check again") }
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Reading the installed apps\u2026", style = MaterialTheme.typography.bodyLarge)
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                }
            }
            return@LazyColumn
        }

        item(key = "summary") { SummaryCard(snapshot, state.checkedAtMillis, state.running, onRefresh) }

        if (!state.notificationsAllowed) {
            item(key = "notifications") { NotificationsCard(onAllowNotifications) }
        }

        val recent = snapshot.installedSince((state.checkedAtMillis ?: 0) - RECENT_DAYS * 24L * 3600 * 1000)
        if (recent.isNotEmpty()) {
            item(key = "heading-recent") { AuditHeading("Installed in the last $RECENT_DAYS days (${recent.size})") }
            item(key = "recent") { AppListCard(recent, snapshot, onOpenSettings) }
        }

        val outside = snapshot.outsidePlay
        item(key = "heading-outside") { AuditHeading("Not from the Play Store (${outside.size})") }
        item(key = "outside") {
            if (outside.isEmpty()) {
                NoteCard("Every app came from the Play Store or with the phone.")
            } else {
                AppListCard(outside, snapshot, onOpenSettings)
            }
        }
        if (snapshot.sourceFailures > 0) {
            item(key = "source-failures") {
                NoteCard("Android would not say where ${snapshot.sourceFailures} app(s) came from. They are listed above as having no record.")
            }
        }

        item(key = "heading-access") { AuditHeading("High-risk access") }
        items(snapshot.kinds, key = { "kind-${it.kind.wire}" }) { result ->
            KindCard(result, snapshot, onOpenSettings)
        }

        item(key = "limits") {
            Text(
                "This list shows what Android reports. It cannot find an app that hides from Android, and it does not " +
                    "judge whether an app is misusing access it was given for a good reason.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SummaryCard(snapshot: AuditSnapshot, checkedAtMillis: Long?, running: Boolean, onRefresh: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("${snapshot.total} apps", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold)
            Text(summaryLine(snapshot), style = MaterialTheme.typography.bodyMedium)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = onRefresh, enabled = !running) { Text("Check again") }
                if (checkedAtMillis != null) {
                    val time = DateFormat.getTimeFormat(LocalContext.current).format(Date(checkedAtMillis))
                    Text(
                        "Checked at $time",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

internal fun summaryLine(snapshot: AuditSnapshot): String {
    val installed = snapshot.total - snapshot.preinstalled
    val holding = snapshot.accessByPackage.keys.count { snapshot.apps[it]?.source != InstallSource.PREINSTALLED }
    return "$installed installed by you or a store, ${snapshot.preinstalled} preinstalled. " +
        "${snapshot.outsidePlay.size} not from the Play Store. " +
        "$holding of the installed ones hold high-risk access."
}

@Composable
private fun NotificationsCard(onAllow: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Notifications are off", style = MaterialTheme.typography.titleMedium)
            Text(
                "homeshield cannot tell you when a new app is installed. New apps still show on this screen.",
                style = MaterialTheme.typography.bodyMedium,
            )
            Button(onClick = onAllow) { Text("Allow notifications") }
        }
    }
}

@Composable
private fun AuditHeading(text: String) {
    Text(
        text,
        modifier = Modifier.padding(top = 8.dp).semantics { heading() },
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
}

@Composable
private fun NoteCard(text: String) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Text(text, modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun AppListCard(apps: List<AuditedApp>, snapshot: AuditSnapshot, onOpenSettings: (SettingsLink) -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column {
            apps.forEachIndexed { index, app ->
                if (index > 0) HorizontalDivider()
                AppRow(app, snapshot.accessByPackage[app.packageName].orEmpty(), onOpenSettings)
            }
        }
    }
}

/** One app. Tapping it opens the app's own page in Settings, where it can be inspected or removed. */
@Composable
private fun AppRow(app: AuditedApp, access: List<AccessKind>, onOpenSettings: (SettingsLink) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClickLabel = "Open this app in Settings") {
                onOpenSettings(SettingsLinks.appDetails(app.packageName, app.label))
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(app.label, style = MaterialTheme.typography.titleSmall)
        Text(
            app.packageName,
            style = MaterialTheme.typography.bodySmall,
            fontFamily = FontFamily.Monospace,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            describeSource(app),
            style = MaterialTheme.typography.bodySmall,
            // The words say it; the colour only draws the eye to sideloaded apps.
            color = if (app.source.isSideloaded()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = if (app.source.isSideloaded()) FontWeight.SemiBold else FontWeight.Normal,
        )
        if (access.isNotEmpty()) {
            Text(
                "Has: " + access.joinToString(", ") { it.title.lowercase() },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun KindCard(result: KindResult, snapshot: AuditSnapshot, onOpenSettings: (SettingsLink) -> Unit) {
    val link = linkFor(result.kind)
    // Apps the owner installed come first; the ones that came with the phone after them.
    val apps = result.packages.mapNotNull { snapshot.apps[it] }
        .sortedWith(compareBy({ it.source == InstallSource.PREINSTALLED }, { it.label.lowercase() }))
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${result.kind.title} (${countLabel(result)})", style = MaterialTheme.typography.titleMedium)
                Text(result.kind.why, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                kindMessage(result)?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
            }
            for (app in apps) {
                HorizontalDivider()
                AppRow(app, emptyList(), onOpenSettings)
            }
            HorizontalDivider()
            Column(modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp)) {
                Text(link.path, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { onOpenSettings(link) }, contentPadding = PaddingValues(0.dp)) {
                    Text("Compare with Settings")
                }
            }
        }
    }
}

internal fun countLabel(result: KindResult): String = when (result.basis) {
    AccessBasis.GRANTED -> if (result.packages.size == 1) "1 app" else "${result.packages.size} apps"
    AccessBasis.REQUESTED -> "${result.packages.size} asked"
    AccessBasis.UNREADABLE -> "could not be read"
}

/** The sentence under a kind's description. Never says "none" for something that could not be read. */
internal fun kindMessage(result: KindResult): String? = when {
    result.basis == AccessBasis.UNREADABLE -> "Check this one in Settings. ${result.note.orEmpty()}".trim()
    result.note != null -> result.note
    result.packages.isNotEmpty() -> null
    // Open questions from the device probe (docs/VERIFICATION.md): these two
    // readings have not yet been seen to list another app's service or admin.
    result.kind == AccessKind.ACCESSIBILITY || result.kind == AccessKind.DEVICE_ADMIN ->
        "None found. This reading has not yet been confirmed on this phone, so compare it with Settings."
    else -> "None."
}

internal fun linkFor(kind: AccessKind): SettingsLink = when (kind) {
    AccessKind.ACCESSIBILITY -> SettingsLinks.accessibility
    AccessKind.DEVICE_ADMIN -> SettingsLinks.deviceAdmins
    AccessKind.NOTIFICATION_LISTENER -> SettingsLinks.notificationListeners
    AccessKind.OVERLAY -> SettingsLinks.overlay
    AccessKind.USAGE_ACCESS -> SettingsLinks.usageAccess
    AccessKind.ALL_FILES -> SettingsLinks.allFiles
    AccessKind.INSTALL_PACKAGES -> SettingsLinks.unknownSources
}
