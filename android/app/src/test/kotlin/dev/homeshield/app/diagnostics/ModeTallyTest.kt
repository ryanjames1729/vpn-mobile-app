package dev.homeshield.app.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ModeTallyTest {
    @Test
    fun `counts each mode in its own bucket`() {
        val tally = ModeTally()
        listOf(
            ModeTally.MODE_ALLOWED, ModeTally.MODE_ALLOWED, ModeTally.MODE_IGNORED,
            ModeTally.MODE_ERRORED, ModeTally.MODE_DEFAULT, ModeTally.MODE_FOREGROUND, 99,
        ).forEach(tally::record)

        assertEquals(2, tally.allowed)
        assertEquals(1, tally.ignored)
        assertEquals(1, tally.errored)
        assertEquals(1, tally.default)
        assertEquals(1, tally.foreground)
        assertEquals(1, tally.other)
        assertEquals(7, tally.total)
        assertTrue(tally.clean)
        assertFalse(tally.fullyBlocked)
    }

    @Test
    fun `all calls refused means fully blocked`() {
        val tally = ModeTally()
        repeat(3) { tally.recordException(SecurityException("denied")) }
        assertTrue(tally.fullyBlocked)
        assertFalse(tally.clean)
        assertEquals(3, tally.securityExceptions)
    }

    @Test
    fun `some refused is neither clean nor fully blocked`() {
        val tally = ModeTally()
        tally.record(ModeTally.MODE_ALLOWED)
        tally.recordException(SecurityException("denied"))
        tally.recordException(IllegalArgumentException("bad op"))
        assertFalse(tally.fullyBlocked)
        assertFalse(tally.clean)
        assertEquals(1, tally.otherExceptions)
    }

    @Test
    fun `an empty tally is not blocked`() {
        val tally = ModeTally()
        assertFalse(tally.fullyBlocked)
        assertTrue(tally.clean)
        assertEquals(0, tally.total)
    }

    @Test
    fun `format lists every bucket`() {
        val tally = ModeTally()
        tally.record(ModeTally.MODE_ALLOWED)
        assertEquals(
            "allowed=1 ignored=0 errored=0 default=0 foreground=0 other=0 refused=0 failed=0",
            tally.format(),
        )
    }
}
