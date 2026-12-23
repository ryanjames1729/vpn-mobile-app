package dev.homeshield.app.diagnostics

import android.content.Context

/** One question about what this phone lets a normal app do. */
interface Probe {
    val id: String
    val title: String

    /** May block. Always called off the main thread. */
    fun run(context: Context): ProbeResult
}

/**
 * Runs [block] and turns any exception into a result, so one failing probe
 * never stops the rest. A [SecurityException] means Android refused the call,
 * which is itself the answer the probe was looking for.
 */
fun guard(id: String, title: String, block: () -> ProbeResult): ProbeResult =
    try {
        block()
    } catch (e: SecurityException) {
        ProbeResult(
            id = id,
            title = title,
            status = ProbeStatus.BLOCKED,
            summary = "Android refused this call.",
            facts = mapOf("exception" to describe(e)),
        )
    } catch (e: Exception) {
        ProbeResult(
            id = id,
            title = title,
            status = ProbeStatus.ERROR,
            summary = "Unexpected failure.",
            facts = mapOf("exception" to describe(e)),
        )
    }

/** Class name and message, trimmed so one odd message cannot bloat the report. */
fun describe(t: Throwable): String {
    val message = t.message?.take(200)
    return if (message.isNullOrBlank()) t.javaClass.simpleName else "${t.javaClass.simpleName}: $message"
}

/** Evaluates [read] and reports the value, "null", or the refusal. */
fun attempt(read: () -> Any?): String =
    try {
        read()?.toString() ?: "null"
    } catch (e: Exception) {
        "!${describe(e)}"
    }
