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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.homeshield.app.posture.CRITICAL_CAP
import dev.homeshield.app.posture.CheckResult
import dev.homeshield.app.posture.ManualItem
import dev.homeshield.app.posture.PostureRunner
import dev.homeshield.app.posture.PostureState
import dev.homeshield.app.posture.Score
import dev.homeshield.app.posture.SettingsLink
import java.util.Date

@Composable
fun PostureScreen(
    state: PostureUiState,
    onRefresh: () -> Unit,
    onOpenSettings: (SettingsLink) -> Unit,
    modifier: Modifier = Modifier,
) {
    val report = state.report
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (report == null) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Checking this phone\u2026", style = MaterialTheme.typography.bodyLarge)
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            return@LazyColumn
        }

        item { ScoreCard(report.score, state.checkedAtMillis, state.running, onRefresh) }

        // Most urgent first: what fails, then what could not be read, then what passes.
        val groups = listOf(
            "Needs attention" to PostureState.FAIL,
            "Check manually" to PostureState.UNKNOWN,
            "Passing" to PostureState.PASS,
        )
        for ((heading, wanted) in groups) {
            val group = report.results.filter { it.state == wanted }.sortedBy { it.severity.ordinal }
            if (group.isEmpty()) continue
            item(key = "heading-$heading") { SectionHeading("$heading (${group.size})") }
            items(group, key = { it.id }) { result -> CheckCard(result, onOpenSettings) }
        }

        item(key = "heading-manual") {
            SectionHeading("Not scored: check these yourself")
        }
        items(PostureRunner.manualItems, key = { "manual-${it.title}" }) { item ->
            ManualCard(item, onOpenSettings)
        }

        item(key = "limits") {
            Text(
                "This list reads Android's own settings. It cannot detect spyware or a system that has been " +
                    "taken over, and a phone in that state can report whatever it likes.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ScoreCard(score: Score, checkedAtMillis: Long?, running: Boolean, onRefresh: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val value = score.value
            if (value == null) {
                Text("No score", style = MaterialTheme.typography.headlineMedium)
                Text("None of the items could be read, so there is nothing to score.", style = MaterialTheme.typography.bodyMedium)
            } else {
                Row(
                    modifier = Modifier.clearAndSetSemantics { contentDescription = "Score $value out of 100" },
                    verticalAlignment = Alignment.Bottom,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(value.toString(), style = MaterialTheme.typography.displayLarge, fontWeight = FontWeight.SemiBold)
                    Text(
                        "out of 100",
                        modifier = Modifier.padding(bottom = 10.dp),
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                LinearProgressIndicator(
                    progress = { value / 100f },
                    modifier = Modifier.fillMaxWidth().clearAndSetSemantics { },
                )
                if (score.capped) {
                    Text(
                        "Held at $CRITICAL_CAP while a critical item needs attention. Without that limit it would be ${score.uncapped}.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
            Text(summaryLine(score), style = MaterialTheme.typography.bodyMedium)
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

internal fun summaryLine(score: Score): String {
    val parts = buildList {
        add("${score.passed} pass")
        add(if (score.failed == 1) "1 needs attention" else "${score.failed} need attention")
        if (score.unknown > 0) add("${score.unknown} to check by hand")
    }
    return parts.joinToString(", ") + "."
}

@Composable
private fun SectionHeading(text: String) {
    Text(
        text,
        modifier = Modifier.padding(top = 8.dp).semantics { heading() },
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
    )
}

@Composable
private fun CheckCard(result: CheckResult, onOpenSettings: (SettingsLink) -> Unit) {
    val link = result.link
    LinkCard(link, onOpenSettings) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StateChip(result.state)
            Text(result.title, style = MaterialTheme.typography.titleMedium)
        }
        Text(result.detail, style = MaterialTheme.typography.bodyMedium)

        if (result.onDeviceOnly.isNotEmpty()) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                for (line in result.onDeviceOnly) {
                    Text(line, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                }
            }
        }
        if (result.state != PostureState.PASS) {
            Text(result.why, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        // Server alerts name a check by its id, so the id is shown for matching one to the other.
        Text(
            "Importance: ${result.severity.label}. Named ${result.id} in alerts.",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ManualCard(item: ManualItem, onOpenSettings: (SettingsLink) -> Unit) {
    LinkCard(item.link, onOpenSettings) {
        Text(item.title, style = MaterialTheme.typography.titleMedium)
        Text(item.why, style = MaterialTheme.typography.bodyMedium)
    }
}

/**
 * A card that opens [link] when tapped. The whole card is one tap target and
 * one item for a screen reader; the last line says where a tap leads.
 */
@Composable
private fun LinkCard(
    link: SettingsLink?,
    onOpenSettings: (SettingsLink) -> Unit,
    content: @Composable () -> Unit,
) {
    val colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
    val body: @Composable () -> Unit = {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            content()
            if (link != null) {
                HorizontalDivider()
                Text(link.path, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    "Open settings",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
    if (link == null) {
        Card(modifier = Modifier.fillMaxWidth(), colors = colors) { body() }
    } else {
        Card(onClick = { onOpenSettings(link) }, modifier = Modifier.fillMaxWidth(), colors = colors) { body() }
    }
}

/** The state is always written out in words; color only reinforces it. */
@Composable
private fun StateChip(state: PostureState) {
    val scheme = MaterialTheme.colorScheme
    val status = statusColors()
    val (label, background, foreground) = when (state) {
        PostureState.PASS -> Triple("Pass", status.pass, status.onPass)
        PostureState.FAIL -> Triple("Fail", scheme.error, scheme.onError)
        PostureState.UNKNOWN -> Triple("Check manually", status.unknown, status.onUnknown)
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
