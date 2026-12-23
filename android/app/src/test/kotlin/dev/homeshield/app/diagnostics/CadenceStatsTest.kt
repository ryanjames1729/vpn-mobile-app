package dev.homeshield.app.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CadenceStatsTest {
    @Test
    fun `no runs gives empty stats`() {
        val stats = CadenceStats.from(emptyList())
        assertEquals(0, stats.runs)
        assertNull(stats.firstEpochSeconds)
        assertNull(stats.medianIntervalMinutes)
    }

    @Test
    fun `one run has no intervals`() {
        val stats = CadenceStats.from(listOf(1000))
        assertEquals(1, stats.runs)
        assertEquals(1000L, stats.firstEpochSeconds)
        assertEquals(1000L, stats.lastEpochSeconds)
        assertNull(stats.minIntervalMinutes)
        assertNull(stats.maxIntervalMinutes)
    }

    @Test
    fun `intervals are in minutes and input order does not matter`() {
        // Runs at 0, 60, 150 and 390 minutes, given out of order.
        val stats = CadenceStats.from(listOf(150L * 60, 0L, 390L * 60, 60L * 60))
        assertEquals(4, stats.runs)
        assertEquals(0L, stats.firstEpochSeconds)
        assertEquals(390L * 60, stats.lastEpochSeconds)
        assertEquals(60L, stats.minIntervalMinutes)
        assertEquals(90L, stats.medianIntervalMinutes)
        assertEquals(240L, stats.maxIntervalMinutes)
    }

    @Test
    fun `a steady hourly job reports sixty throughout`() {
        val stats = CadenceStats.from((0L..5L).map { it * 3600 })
        assertEquals(60L, stats.minIntervalMinutes)
        assertEquals(60L, stats.medianIntervalMinutes)
        assertEquals(60L, stats.maxIntervalMinutes)
    }
}
