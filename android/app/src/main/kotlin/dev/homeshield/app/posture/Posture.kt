package dev.homeshield.app.posture

import dev.homeshield.app.device.Read

/**
 * The result of one check. [wire] is the word sent to the server in a
 * check-in (docs/ARCHITECTURE.md section 5.1).
 */
enum class PostureState(val wire: String) {
    PASS("pass"),
    FAIL("fail"),

    /** The app could not read the setting. Shown as "check manually", never as a pass. */
    UNKNOWN("unknown"),
}

/** How much a check counts. Weights are those of docs/ARCHITECTURE.md section 8.4. */
enum class Severity(val wire: String, val weight: Int, val label: String) {
    CRITICAL("critical", 25, "Critical"),
    HIGH("high", 15, "High"),
    MEDIUM("medium", 8, "Medium"),
}

/** What a check found. [onDeviceOnly] may name apps; it is shown on screen and never sent anywhere. */
data class Finding(
    val state: PostureState,
    val detail: String,
    val onDeviceOnly: List<String> = emptyList(),
)

/** One question about the phone's protection, answered from a [PhoneState]. */
interface PostureCheck {
    /** Stable name, sent to the server. Lower-case letters, digits and underscores. */
    val id: String
    val title: String
    val severity: Severity

    /** One sentence on why the setting matters, shown when the check does not pass. */
    val why: String

    /** Where the setting lives. Null when there is nothing to change in Settings. */
    val link: SettingsLink?

    fun evaluate(phone: PhoneState): Finding
}

/** A check together with what it found. */
data class CheckResult(
    val id: String,
    val title: String,
    val severity: Severity,
    val why: String,
    val link: SettingsLink?,
    val state: PostureState,
    val detail: String,
    val onDeviceOnly: List<String> = emptyList(),
)

/** A protection no API exposes. Listed so it is not forgotten; never scored. */
data class ManualItem(
    val title: String,
    val why: String,
    val link: SettingsLink,
)

data class PostureReport(
    val results: List<CheckResult>,
    val score: Score,
)

/** Shorthand used by the checks. */
internal fun pass(detail: String) = Finding(PostureState.PASS, detail)

internal fun fail(detail: String, onDeviceOnly: List<String> = emptyList()) =
    Finding(PostureState.FAIL, detail, onDeviceOnly)

internal fun unknown(detail: String) = Finding(PostureState.UNKNOWN, detail)

/** Turns a refused read into "unknown", and hands a successful one to [onOk]. */
internal inline fun <T> Read<T>.orUnknown(onOk: (T) -> Finding): Finding = when (this) {
    is Read.Ok -> onOk(value)
    is Read.Refused -> unknown("This app could not read it ($reason).")
}
