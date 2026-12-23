package dev.homeshield.app.diagnostics

import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json

/** How a probe turned out. */
@Serializable
enum class ProbeStatus {
    /** The API answered. The posture and audit features can rely on it. */
    WORKS,

    /** Android refused the call. The feature must fall back or show "check manually". */
    BLOCKED,

    /** Something unexpected happened. Needs a look before relying on it. */
    ERROR,

    /** Informational, or it cannot be judged without a person comparing against Settings. */
    INFO,
}

/**
 * The outcome of one probe.
 *
 * [facts] is exported when the user shares the report. It must hold only
 * setting states, counts and API behavior, never the names of installed apps.
 *
 * [onDeviceOnly] is shown on screen so the user can compare against Settings.
 * It is marked [Transient] and is never part of the exported JSON.
 */
@Serializable
data class ProbeResult(
    val id: String,
    val title: String,
    val status: ProbeStatus,
    val summary: String,
    val facts: Map<String, String> = emptyMap(),
    @Transient val onDeviceOnly: List<String> = emptyList(),
)

@Serializable
data class DiagnosticsReport(
    val schema: Int = 1,
    val generatedAtEpochSeconds: Long,
    val appVersion: String,
    val results: List<ProbeResult>,
) {
    fun toJson(): String = reportJson.encodeToString(serializer(), this)
}

private val reportJson = Json {
    prettyPrint = true
    encodeDefaults = true
}

/**
 * One line for the system log when a run finishes: probe ids and statuses
 * only, so it is safe to log. The emulator smoke test in CI waits for it.
 */
fun finishedLogLine(results: List<ProbeResult>): String {
    fun ids(status: ProbeStatus) = results.filter { it.status == status }.joinToString(",") { it.id }
    return "diagnostics finished results=${results.size}" +
        " works=[${ids(ProbeStatus.WORKS)}]" +
        " blocked=[${ids(ProbeStatus.BLOCKED)}]" +
        " error=[${ids(ProbeStatus.ERROR)}]" +
        " info=[${ids(ProbeStatus.INFO)}]"
}
