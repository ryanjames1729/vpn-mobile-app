package dev.homeshield.app.posture

/**
 * [value] is null when no item could be read, so there is nothing to score.
 * [capped] is true when a failing critical item held the score down, and
 * [uncapped] is what the score would be without that limit.
 */
data class Score(
    val value: Int?,
    val uncapped: Int?,
    val capped: Boolean,
    val passed: Int,
    val failed: Int,
    val unknown: Int,
)

/** The most the score can be while any critical item fails. */
const val CRITICAL_CAP = 49

/**
 * docs/ARCHITECTURE.md section 8.4: 100 x (weight of passing items) divided
 * by (weight of items that pass or fail), rounded down. Unknown items count
 * for nothing either way. Any failing critical item caps the score.
 */
fun score(results: List<CheckResult>): Score {
    val passed = results.filter { it.state == PostureState.PASS }
    val failed = results.filter { it.state == PostureState.FAIL }
    val unknown = results.count { it.state == PostureState.UNKNOWN }

    val passWeight = passed.sumOf { it.severity.weight }
    val judgedWeight = passWeight + failed.sumOf { it.severity.weight }
    if (judgedWeight == 0) {
        return Score(null, uncapped = null, capped = false, passed = 0, failed = 0, unknown = unknown)
    }

    val raw = 100 * passWeight / judgedWeight
    val criticalFails = failed.any { it.severity == Severity.CRITICAL }
    val capped = criticalFails && raw > CRITICAL_CAP
    return Score(
        value = if (capped) CRITICAL_CAP else raw,
        uncapped = raw,
        capped = capped,
        passed = passed.size,
        failed = failed.size,
        unknown = unknown,
    )
}
