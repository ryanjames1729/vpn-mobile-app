package dev.homeshield.app.diagnostics.probes

import android.content.Context
import dev.homeshield.app.diagnostics.CadenceStats
import dev.homeshield.app.diagnostics.Probe
import dev.homeshield.app.diagnostics.ProbeResult
import dev.homeshield.app.diagnostics.ProbeStatus
import dev.homeshield.app.work.HeartbeatLog

/** Probe 11: how often does Android really run an hourly background job? */
class HeartbeatProbe : Probe {
    override val id = "background_cadence"
    override val title = "Background job cadence"

    override fun run(context: Context): ProbeResult {
        val stats = CadenceStats.from(HeartbeatLog.read(context))
        val facts = linkedMapOf(
            "runs" to stats.runs.toString(),
            "first_epoch_seconds" to stats.firstEpochSeconds.toString(),
            "last_epoch_seconds" to stats.lastEpochSeconds.toString(),
            "min_interval_minutes" to stats.minIntervalMinutes.toString(),
            "median_interval_minutes" to stats.medianIntervalMinutes.toString(),
            "max_interval_minutes" to stats.maxIntervalMinutes.toString(),
        )
        val summary = when {
            stats.runs < 2 -> "${stats.runs} run(s) recorded so far. Leave the app installed for a day, then run again."
            else -> "${stats.runs} runs. Interval between runs: shortest ${stats.minIntervalMinutes} min, " +
                "typical ${stats.medianIntervalMinutes} min, longest ${stats.maxIntervalMinutes} min. Target is 60."
        }
        return ProbeResult(id, title, ProbeStatus.INFO, summary, facts)
    }
}
