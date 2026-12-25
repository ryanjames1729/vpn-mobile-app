package dev.homeshield.app.enroll

import dev.homeshield.app.enroll.EnrollmentWindow.Ignored
import dev.homeshield.app.enroll.EnrollmentWindow.Offer
import dev.homeshield.app.enroll.EnrollmentWindow.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EnrollmentWindowTest {
    private var clock = 1_000_000L
    private var enrolled = false
    private val window = EnrollmentWindow({ clock }, { enrolled })
    private val minute = 60_000L
    private val link = TestLinks.link()

    @Test
    fun `a link is ignored unless enroll was tapped`() {
        assertEquals(Offer.Refused(Ignored.NOT_ARMED), window.offer(link))
        assertEquals(State.Idle, window.state())
        assertNull(window.take())
    }

    @Test
    fun `a link is accepted within five minutes of the tap`() {
        assertTrue(window.arm())
        clock += 5 * minute - 1
        assertTrue(window.offer(link) is Offer.Accepted)
        assertEquals("https://10.8.0.1:8443", (window.state() as State.Pending).link.serverUrl)
    }

    @Test
    fun `a link is ignored once five minutes have passed`() {
        window.arm()
        clock += 5 * minute
        assertEquals(State.Idle, window.state())
        assertEquals(Offer.Refused(Ignored.NOT_ARMED), window.offer(link))
    }

    @Test
    fun `the first link closes the window to any other`() {
        window.arm()
        assertTrue(window.offer(link) is Offer.Accepted)
        val second = TestLinks.link(url = "https://10.9.9.9:8443")
        assertEquals(Offer.Refused(Ignored.ALREADY_HAVE_ONE), window.offer(second))
        // The one waiting for confirmation is still the first.
        assertEquals("https://10.8.0.1:8443", (window.state() as State.Pending).link.serverUrl)
    }

    @Test
    fun `a link that cannot be used leaves the window open for the real one`() {
        window.arm()
        assertTrue(window.offer("homeshield://enroll?x=1") is Offer.Bad)
        assertTrue(window.offer(TestLinks.link(url = "https://8.8.8.8:8443")) is Offer.Bad)
        assertTrue(window.state() is State.Armed)
        assertTrue(window.offer(link) is Offer.Accepted)
    }

    @Test
    fun `an enrolled phone ignores links and cannot be armed`() {
        enrolled = true
        assertFalse(window.arm())
        assertEquals(Offer.Refused(Ignored.ENROLLED), window.offer(link))
        assertEquals(State.Idle, window.state())
    }

    @Test
    fun `enrolling while a window is open closes it`() {
        window.arm()
        enrolled = true
        assertEquals(Offer.Refused(Ignored.ENROLLED), window.offer(link))
        assertEquals(State.Idle, window.state())

        enrolled = false
        window.arm()
        window.offer(link)
        enrolled = true
        assertNull(window.take())
    }

    @Test
    fun `a confirmed link is handed over once`() {
        window.arm()
        window.offer(link)
        assertNotNull(window.take())
        assertNull(window.take())
        assertEquals(State.Idle, window.state())
        // The window is closed again: a new link needs a new tap.
        assertEquals(Offer.Refused(Ignored.NOT_ARMED), window.offer(link))
    }

    @Test
    fun `a waiting link lapses five minutes after it arrived`() {
        window.arm()
        clock += 4 * minute
        window.offer(link)
        clock += 5 * minute - 1
        assertTrue(window.state() is State.Pending)
        clock += 1
        assertEquals(State.Idle, window.state())
        assertNull(window.take())
    }

    @Test
    fun `cancel forgets the link and closes the window`() {
        window.arm()
        window.offer(link)
        window.cancel()
        assertEquals(State.Idle, window.state())
        assertNull(window.take())
        assertEquals(Offer.Refused(Ignored.NOT_ARMED), window.offer(link))
    }

    @Test
    fun `tapping enroll again starts a fresh five minutes and drops a waiting link`() {
        window.arm()
        window.offer(link)
        clock += 2 * minute
        assertTrue(window.arm())
        assertEquals(State.Armed(clock + 5 * minute), window.state())
        assertNull(window.take())
    }
}
