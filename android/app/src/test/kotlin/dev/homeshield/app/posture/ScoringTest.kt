package dev.homeshield.app.posture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScoringTest {
    private var next = 0

    private fun item(severity: Severity, state: PostureState) = CheckResult(
        id = "item_${next++}", title = "", severity = severity, why = "", link = null, state = state, detail = "",
    )

    private fun items(vararg pairs: Pair<Severity, PostureState>) = pairs.map { item(it.first, it.second) }

    @Test
    fun `weights are 25, 15 and 8`() {
        assertEquals(listOf(25, 15, 8), listOf(Severity.CRITICAL, Severity.HIGH, Severity.MEDIUM).map { it.weight })
    }

    @Test
    fun `all passing is 100 and all failing is 0`() {
        assertEquals(100, score(items(Severity.CRITICAL to PostureState.PASS, Severity.MEDIUM to PostureState.PASS)).value)
        assertEquals(0, score(items(Severity.HIGH to PostureState.FAIL, Severity.MEDIUM to PostureState.FAIL)).value)
    }

    @Test
    fun `the score is the passing share of the judged weight, rounded down`() {
        // 25 + 15 pass, 8 fails: 100 * 40 / 48 = 83.3
        val result = score(
            items(Severity.CRITICAL to PostureState.PASS, Severity.HIGH to PostureState.PASS, Severity.MEDIUM to PostureState.FAIL),
        )
        assertEquals(83, result.value)
        assertFalse(result.capped)
        assertEquals(2, result.passed)
        assertEquals(1, result.failed)
        assertEquals(0, result.unknown)
    }

    @Test
    fun `rounding never reaches 100 while something fails`() {
        val many = List(200) { item(Severity.CRITICAL, PostureState.PASS) } + item(Severity.MEDIUM, PostureState.FAIL)
        assertEquals(99, score(many).value)
    }

    @Test
    fun `unknown items count for nothing either way`() {
        val judged = items(Severity.HIGH to PostureState.PASS, Severity.HIGH to PostureState.FAIL)
        val withUnknown = judged + items(Severity.CRITICAL to PostureState.UNKNOWN, Severity.MEDIUM to PostureState.UNKNOWN)
        assertEquals(50, score(judged).value)
        assertEquals(50, score(withUnknown).value)
        assertEquals(2, score(withUnknown).unknown)
    }

    @Test
    fun `a failing critical item caps the score at 49`() {
        val result = score(
            items(Severity.CRITICAL to PostureState.FAIL) + List(10) { item(Severity.HIGH, PostureState.PASS) },
        )
        assertEquals(49, result.value)
        assertTrue(result.capped)
        // What the screen shows next to the cap: 150 of 175.
        assertEquals(85, result.uncapped)
    }

    @Test
    fun `the cap does not raise a score that is already lower`() {
        val result = score(items(Severity.CRITICAL to PostureState.FAIL, Severity.MEDIUM to PostureState.PASS))
        assertEquals(100 * 8 / 33, result.value)
        assertEquals(result.value, result.uncapped)
        assertFalse(result.capped)
    }

    @Test
    fun `an unknown critical item does not cap the score`() {
        val result = score(items(Severity.CRITICAL to PostureState.UNKNOWN, Severity.HIGH to PostureState.PASS))
        assertEquals(100, result.value)
        assertFalse(result.capped)
    }

    @Test
    fun `a failing high item does not cap the score`() {
        val result = score(items(Severity.HIGH to PostureState.FAIL) + List(10) { item(Severity.HIGH, PostureState.PASS) })
        assertEquals(90, result.value)
        assertFalse(result.capped)
    }

    @Test
    fun `there is no score when nothing could be read`() {
        assertNull(score(items(Severity.CRITICAL to PostureState.UNKNOWN)).value)
        assertNull(score(emptyList()).value)
        assertNull(score(emptyList()).uncapped)
        assertEquals(1, score(items(Severity.CRITICAL to PostureState.UNKNOWN)).unknown)
    }
}
