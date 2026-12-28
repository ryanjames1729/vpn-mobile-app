package dev.homeshield.app.checkin

import dev.homeshield.app.data.CheckInHistory
import dev.homeshield.app.device.Read
import dev.homeshield.app.net.CallOutcome
import dev.homeshield.app.posture.FakePhoneState
import dev.homeshield.app.posture.PostureRunner
import dev.homeshield.app.posture.VpnState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CheckInRulesTest {
    private val outcomes = listOf(
        CallOutcome.Accepted(1, 3600, null), CallOutcome.ClockSkew(2_000, 1_000), CallOutcome.Refused,
        CallOutcome.Rejected("too many posture items"), CallOutcome.TooMany, CallOutcome.ServerError(500),
        CallOutcome.BadAnswer, CallOutcome.PinMismatch, CallOutcome.Unreachable("ConnectException"),
        CallOutcome.LocalFailure("ProviderException"),
    )

    @Test
    fun `the server's interval is followed within what android allows`() {
        assertEquals(3600, nextIntervalSeconds(3600))
        assertEquals(900, nextIntervalSeconds(60)) // the server allows a minute; Android does not
        assertEquals(900, nextIntervalSeconds(900))
        assertEquals(901, nextIntervalSeconds(901))
        assertEquals(86_400, nextIntervalSeconds(86_400))
        assertEquals(86_400, nextIntervalSeconds(10_000_000))
        assertEquals(900, nextIntervalSeconds(-1))
    }

    @Test
    fun `only failures that could pass later are retried`() {
        assertEquals(
            setOf("unreachable", "too_many", "server_error"),
            outcomes.filter(::worthRetrying).map(::logWord).toSet(),
        )
    }

    @Test
    fun `log words are distinct and carry no detail`() {
        val words = outcomes.map(::logWord)
        assertEquals(words.size, words.toSet().size)
        assertTrue(words.all { Regex("^[a-z_]+$").matches(it) })
    }

    @Test
    fun `every outcome has something to say for both a check-in and an enrollment`() {
        for (outcome in outcomes) {
            assertTrue(describeCheckIn(outcome).length > 10 && describeEnrollment(outcome).length > 5)
        }
        assertEquals("Accepted by the server.", describeCheckIn(outcomes[0]))
    }

    @Test
    fun `a clock difference says how far and which way`() {
        val ahead = describeCheckIn(CallOutcome.ClockSkew(serverTime = 1_000_000, phoneTime = 1_000_000 + 47 * 60))
        assertTrue(ahead, "about 47 minutes ahead of the server's" in ahead)
        val behind = describeEnrollment(CallOutcome.ClockSkew(serverTime = 1_000_000, phoneTime = 1_000_000 - 6 * 60))
        assertTrue(behind, "about 6 minutes behind the server's" in behind)
    }

    @Test
    fun `a wrong certificate says nothing was sent, and a failed enrollment says to look for a stray device`() {
        assertTrue("Nothing was sent" in describeCheckIn(CallOutcome.PinMismatch))
        assertTrue("Nothing was sent" in describeEnrollment(CallOutcome.PinMismatch))
        for (outcome in listOf(CallOutcome.Refused, CallOutcome.BadAnswer, CallOutcome.Unreachable("SocketTimeoutException"))) {
            assertTrue(describeEnrollment(outcome), "admin.sh devices" in describeEnrollment(outcome))
        }
        assertTrue("WireGuard" in describeCheckIn(CallOutcome.Unreachable("ConnectException")))
    }

    @Test
    fun `a failure on the phone itself is not blamed on the server or the tunnel`() {
        val failed = CallOutcome.LocalFailure("ProviderException")
        assertEquals("failed_locally", logWord(failed))
        for (text in listOf(describeEnrollment(failed), describeCheckIn(failed))) {
            assertTrue(text, "(ProviderException)" in text && "othing was sent" in text)
            assertFalse(text, "WireGuard" in text || "did not answer" in text)
        }
    }

    private val hour = 3600 * 1000L
    private val enrolledAt = 1_000 * hour

    private fun history(success: Long? = null, attempt: Long? = null, ok: Boolean = false) =
        CheckInHistory(success, attempt, "message", ok, 3600, null)

    private fun notices(
        phone: FakePhoneState = FakePhoneState(),
        history: CheckInHistory = history(success = enrolledAt, attempt = enrolledAt, ok = true),
        now: Long = enrolledAt + hour,
    ) = protectionNotices(PostureRunner.run(phone).results, history, enrolledAt, now).map { it.id }

    @Test
    fun `a phone in good order raises nothing`() {
        assertEquals(emptyList<String>(), notices())
    }

    @Test
    fun `the vpn dropping and the kill switch going off each raise their own warning`() {
        assertEquals(listOf(NOTICE_VPN_DOWN), notices(FakePhoneState(vpn = Read.Ok(VpnState.NOT_VPN))))
        // The tunnel dropped with the kill switch on: the owner is told, though nothing can reach the server.
        assertEquals(listOf(NOTICE_VPN_DOWN), notices(FakePhoneState(vpn = Read.Ok(VpnState.HELD_WITHOUT_VPN))))
        assertEquals(listOf(NOTICE_LOCKDOWN_OFF), notices(FakePhoneState().apply { secure["always_on_vpn_lockdown"] = Read.Ok("0") }))
        val both = FakePhoneState(vpn = Read.Ok(VpnState.NOT_VPN)).apply { secure["always_on_vpn_lockdown"] = Read.Ok("0") }
        assertEquals(listOf(NOTICE_VPN_DOWN, NOTICE_LOCKDOWN_OFF), notices(both))
    }

    @Test
    fun `what cannot be read raises no warning`() {
        assertEquals(emptyList<String>(), notices(FakePhoneState.refusingEverything()))
        assertEquals(emptyList<String>(), notices(FakePhoneState(vpn = Read.Ok(VpnState.NO_NETWORK))))
        assertEquals(emptyList<String>(), notices(FakePhoneState().apply { secure["always_on_vpn_lockdown"] = Read.Ok(null) }))
    }

    @Test
    fun `check-ins failing for more than three hours raise a warning, once there has been a failed attempt`() {
        val failedSince = history(success = enrolledAt, attempt = enrolledAt + 2 * hour, ok = false)
        assertEquals(emptyList<String>(), notices(history = failedSince, now = enrolledAt + 3 * hour))
        assertEquals(listOf(NOTICE_CHECKIN_FAILING), notices(history = failedSince, now = enrolledAt + 3 * hour + 1))

        // Never accepted since enrollment: counted from the enrollment.
        val never = history(success = null, attempt = enrolledAt + hour, ok = false)
        assertEquals(emptyList<String>(), notices(history = never, now = enrolledAt + 3 * hour))
        assertEquals(listOf(NOTICE_CHECKIN_FAILING), notices(history = never, now = enrolledAt + 4 * hour))

        // On a phone enrolled long ago the three hours run from the last accepted report, not from the enrollment.
        val lately = history(success = enrolledAt + 100 * hour, attempt = enrolledAt + 101 * hour, ok = false)
        assertEquals(emptyList<String>(), notices(history = lately, now = enrolledAt + 102 * hour))
        assertEquals(listOf(NOTICE_CHECKIN_FAILING), notices(history = lately, now = enrolledAt + 103 * hour + 1))

        // A long gap with no attempt at all (phone off) is not a failure, and a success ends one.
        assertEquals(emptyList<String>(), notices(history = history(success = enrolledAt, attempt = null), now = enrolledAt + 30 * hour))
        val recovered = history(success = enrolledAt, attempt = enrolledAt + 29 * hour, ok = true)
        assertEquals(emptyList<String>(), notices(history = recovered, now = enrolledAt + 30 * hour))
    }

    @Test
    fun `each warning is raised once and taken down when its cause is gone`() {
        val vpn = ProtectionNotice(NOTICE_VPN_DOWN, "t", "x")
        val lock = ProtectionNotice(NOTICE_LOCKDOWN_OFF, "t", "x")

        val first = noticeChanges(emptySet(), listOf(vpn))
        assertEquals(listOf(vpn), first.raise)
        assertEquals(emptySet<String>(), first.cancel)

        val again = noticeChanges(first.showing, listOf(vpn, lock))
        assertEquals(listOf(lock), again.raise) // the VPN one is not repeated
        assertEquals(setOf(NOTICE_VPN_DOWN, NOTICE_LOCKDOWN_OFF), again.showing)

        val fixed = noticeChanges(again.showing, listOf(lock))
        assertEquals(emptyList<ProtectionNotice>(), fixed.raise)
        assertEquals(setOf(NOTICE_VPN_DOWN), fixed.cancel)

        val back = noticeChanges(fixed.showing, listOf(vpn, lock))
        assertEquals(listOf(vpn), back.raise) // a new drop is a new warning
    }

    @Test
    fun `the warnings name no app, address or person`() {
        val all = protectionNotices(
            PostureRunner.run(FakePhoneState(vpn = Read.Ok(VpnState.NOT_VPN)).apply { secure["always_on_vpn_lockdown"] = Read.Ok("0") }).results,
            history(success = null, attempt = enrolledAt + hour, ok = false), enrolledAt, enrolledAt + 5 * hour,
        )
        assertEquals(3, all.size)
        for (notice in all) assertFalse(notice.text, Regex("\\d+\\.\\d+\\.\\d+").containsMatchIn(notice.title + notice.text))
    }
}
