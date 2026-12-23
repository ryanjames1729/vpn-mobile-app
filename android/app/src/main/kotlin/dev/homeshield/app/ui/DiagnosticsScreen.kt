package dev.homeshield.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.homeshield.app.diagnostics.ProbeResult
import dev.homeshield.app.diagnostics.ProbeStatus

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiagnosticsScreen(
    state: DiagnosticsState,
    versionName: String,
    onRun: () -> Unit,
    onShare: () -> Unit,
    onCopy: () -> Unit,
) {
    Scaffold(
        topBar = { TopAppBar(title = { Text("homeshield diagnostics") }) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "This build checks what Android lets a normal app see on this phone. " +
                            "The results decide how the posture and app audit screens are built.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "Sharing sends settings states and counts only. Anything under " +
                            "\"On this phone only\" stays here and is never included.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(onClick = onRun, enabled = !state.running) {
                            Text(if (state.results.isEmpty()) "Run checks" else "Run again")
                        }
                        val done = state.finishedAtEpochSeconds != null
                        OutlinedButton(onClick = onShare, enabled = done) { Text("Share") }
                        OutlinedButton(onClick = onCopy, enabled = done) { Text("Copy") }
                    }
                    if (state.running) {
                        LinearProgressIndicator(
                            progress = { state.results.size.toFloat() / state.total.coerceAtLeast(1) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Text(
                        "Version $versionName",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            items(state.results, key = { it.id }) { result -> ProbeCard(result) }
        }
    }
}

@Composable
private fun ProbeCard(result: ProbeResult) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        SelectionContainer {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatusChip(result.status)
                    Text(result.title, style = MaterialTheme.typography.titleMedium)
                }
                Text(result.summary, style = MaterialTheme.typography.bodyMedium)

                if (result.facts.isNotEmpty()) {
                    HorizontalDivider()
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        for ((key, value) in result.facts) {
                            Text(
                                "$key: $value",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                if (result.onDeviceOnly.isNotEmpty()) {
                    HorizontalDivider()
                    Text("On this phone only", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        for (line in result.onDeviceOnly) {
                            Text(line, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                        }
                    }
                }
            }
        }
    }
}

/** Status is always written out in words; color only reinforces it. */
@Composable
private fun StatusChip(status: ProbeStatus) {
    val scheme = MaterialTheme.colorScheme
    val (label, background, foreground) = when (status) {
        ProbeStatus.WORKS -> Triple("Works", scheme.primaryContainer, scheme.onPrimaryContainer)
        ProbeStatus.BLOCKED -> Triple("Blocked", scheme.errorContainer, scheme.onErrorContainer)
        ProbeStatus.ERROR -> Triple("Error", scheme.errorContainer, scheme.onErrorContainer)
        ProbeStatus.INFO -> Triple("Info", scheme.secondaryContainer, scheme.onSecondaryContainer)
    }
    Surface(color = background, contentColor = foreground, shape = RoundedCornerShape(6.dp)) {
        Text(
            label,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
        )
    }
}
