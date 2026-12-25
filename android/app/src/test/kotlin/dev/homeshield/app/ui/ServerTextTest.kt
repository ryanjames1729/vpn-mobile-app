package dev.homeshield.app.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class ServerTextTest {
    @Test
    fun `time left is said in minutes and seconds`() {
        assertEquals("5 min 0 s", timeLeft(300))
        assertEquals("4 min 59 s", timeLeft(299))
        assertEquals("1 min 0 s", timeLeft(60))
        assertEquals("59 s", timeLeft(59))
        assertEquals("0 s", timeLeft(0))
    }

    @Test
    fun `the check-in interval is said in hours when it is whole hours`() {
        assertEquals("about every hour", intervalText(3600))
        assertEquals("about every 2 hours", intervalText(7200))
        assertEquals("about every 15 minutes", intervalText(900))
        assertEquals("about every 90 minutes", intervalText(5400))
        assertEquals("about every 24 hours", intervalText(86_400))
    }
}
