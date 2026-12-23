package dev.homeshield.app.work

import org.junit.Assert.assertEquals
import org.junit.Test

class HeartbeatLogTest {
    @Test
    fun `append to an empty log`() {
        assertEquals("100", HeartbeatLog.append("", 100, max = 5))
    }

    @Test
    fun `append keeps order`() {
        assertEquals("100,200,300", HeartbeatLog.append("100,200", 300, max = 5))
    }

    @Test
    fun `append drops the oldest entries past the limit`() {
        assertEquals("3,4,5", HeartbeatLog.append("1,2,3,4", 5, max = 3))
    }

    @Test
    fun `parse ignores empty and damaged entries`() {
        assertEquals(listOf(1L, 2L, 3L), HeartbeatLog.parse("1, 2,,x,3,"))
        assertEquals(emptyList<Long>(), HeartbeatLog.parse(""))
    }

    @Test
    fun `append round-trips through parse`() {
        var stored = ""
        for (t in 1L..250L) stored = HeartbeatLog.append(stored, t, HeartbeatLog.MAX_ENTRIES)
        val parsed = HeartbeatLog.parse(stored)
        assertEquals(HeartbeatLog.MAX_ENTRIES, parsed.size)
        assertEquals(51L, parsed.first())
        assertEquals(250L, parsed.last())
    }
}
