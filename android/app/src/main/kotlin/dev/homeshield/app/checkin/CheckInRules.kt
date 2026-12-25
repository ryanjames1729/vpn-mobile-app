package dev.homeshield.app.checkin

import dev.homeshield.app.data.CheckInHistory
import dev.homeshield.app.net.CallOutcome
import dev.homeshield.app.posture.CheckResult
import dev.homeshield.app.posture.PostureState
import kotlin.math.abs

/** The rules around a check-in that need no phone to decide. All of it is unit tested. */

/** Android runs periodic work no more often than every 15 minutes; a day is the longest the phone will stay silent by choice. */
const val MIN_INTERVAL_SECONDS = 15 * 60L
const val MAX_INTERVAL_SECONDS = 24 * 3600L

/** The server says how often to report. The phone follows it within what Android allows. */
fun nextIntervalSeconds(fromServer: Long): Long = fromServer.coerceIn(MIN_INTERVAL_SECONDS, MAX_INTERVAL_SECONDS)

/** A short word for the system log. Never carries an address, an ID or a server message. */
fun logWord(outcome: CallOutcome): String = when (outcome) {
    is CallOutcome.Accepted -> "accepted"
    is CallOutcome.ClockSkew -> "clock_skew"
    CallOutcome.Refused -> "refused"
    is CallOutcome.Rejected -> "rejected"
    CallOutcome.TooMany -> "too_many"
    is CallOutcome.ServerError -> "server_error"
    CallOutcome.BadAnswer -> "bad_answer"
    CallOutcome.PinMismatch -> "pin_mismatch"
    is CallOutcome.Unreachable -> "unreachable"
    is CallOutcome.LocalFailure -> "failed_locally"
}

/** True when trying again later, unchanged, could succeed. */
fun worthRetrying(outcome: CallOutcome): Boolean =
    outcome is CallOutcome.Unreachable || outcome is CallOutcome.TooMany || outcome is CallOutcome.ServerError

private fun skewText(outcome: CallOutcome.ClockSkew): String {
    val minutes = abs(outcome.serverTime - outcome.phoneTime) / 60
    val direction = if (outcome.phoneTime > outcome.serverTime) "ahead of" else "behind"
    return "This phone's clock is about $minutes minutes $direction the server's. Requests are accepted only within 5 minutes. " +
        "Set the phone's date and time to automatic and try again."
}

/** What the Server screen says after an enrollment attempt. */
fun describeEnrollment(outcome: CallOutcome): String = when (outcome) {
    is CallOutcome.Accepted -> "Enrolled."
    is CallOutcome.ClockSkew -> skewText(outcome)
    CallOutcome.Refused ->
        "The server refused the link. It may have expired (links last 15 minutes) or been used already. " +
            "Make a new one with enroll.sh. If you did not use this link yourself, run admin.sh devices on the server and revoke any device that is not yours."
    is CallOutcome.Rejected -> "The server rejected the request: ${outcome.message}."
    CallOutcome.TooMany -> "The server is refusing requests from this address for the moment. Wait a minute and make a new link."
    is CallOutcome.ServerError -> "The server had an error (${outcome.status}). Look at its log, then make a new link."
    CallOutcome.BadAnswer ->
        "The server's answer could not be understood, so this phone is not enrolled. Run admin.sh devices on the server: " +
            "if a new device is listed, revoke it, then make a new link."
    CallOutcome.PinMismatch ->
        "The server that answered does not have the certificate named in the link. Nothing was sent to it. " +
            "Make a new link on your server and compare the fingerprint again."
    is CallOutcome.Unreachable ->
        "The server did not answer (${outcome.kind}). Check that the WireGuard tunnel is connected. " +
            "If admin.sh devices on the server shows a new device anyway, revoke it, then make a new link."
    is CallOutcome.LocalFailure ->
        "This phone could not make its key (${outcome.kind}), so nothing was sent to the server. Tap Enroll and open the link again."
}

/** What the Server screen says after a check-in attempt. */
fun describeCheckIn(outcome: CallOutcome): String = when (outcome) {
    is CallOutcome.Accepted -> "Accepted by the server."
    is CallOutcome.ClockSkew -> skewText(outcome)
    CallOutcome.Refused ->
        "The server refused the check-in. If the device was revoked on the server, or the server was set up again, " +
            "reset the enrollment here and enroll again."
    is CallOutcome.Rejected -> "The server rejected the report: ${outcome.message}."
    CallOutcome.TooMany -> "The server asked this phone to slow down. It will try again later."
    is CallOutcome.ServerError -> "The server had an error (${outcome.status}). It will be tried again."
    CallOutcome.BadAnswer -> "The server's answer could not be understood."
    CallOutcome.PinMismatch ->
        "Something answered at the server's address with a different certificate from the one confirmed at enrollment. " +
            "Nothing was sent to it. If you replaced the server, reset the enrollment and enroll again."
    is CallOutcome.Unreachable -> "The server did not answer (${outcome.kind}). Is the WireGuard tunnel connected?"
    is CallOutcome.LocalFailure -> "The check-in could not be signed or built on this phone (${outcome.kind}). Nothing was sent."
}

/** A warning the phone raises itself, because the server cannot be reached to say it. */
data class ProtectionNotice(val id: String, val title: String, val text: String)

const val NOTICE_VPN_DOWN = "vpn_down"
const val NOTICE_LOCKDOWN_OFF = "lockdown_off"
const val NOTICE_CHECKIN_FAILING = "checkin_failing"

/** How long check-ins may fail before the phone says so. */
const val CHECKIN_FAILING_AFTER_MILLIS = 3 * 3600 * 1000L

/**
 * The warnings that should be showing right now on an enrolled phone.
 * Only a clear "fail" raises one: an item that cannot be read raises nothing.
 */
fun protectionNotices(
    results: List<CheckResult>,
    history: CheckInHistory,
    enrolledAtMillis: Long,
    nowMillis: Long,
): List<ProtectionNotice> = buildList {
    fun failed(id: String) = results.any { it.id == id && it.state == PostureState.FAIL }
    if (failed("vpn_active")) {
        add(
            ProtectionNotice(
                NOTICE_VPN_DOWN, "VPN is not connected",
                "This phone is not using the WireGuard tunnel. Its traffic is not protected by your server, and it cannot report to it.",
            ),
        )
    }
    if (failed("vpn_lockdown")) {
        add(
            ProtectionNotice(
                NOTICE_LOCKDOWN_OFF, "\"Block connections without VPN\" is off",
                "If the tunnel drops, apps will use the network directly. Turn the setting back on in the VPN settings.",
            ),
        )
    }
    val since = history.lastSuccessMillis ?: enrolledAtMillis
    if (history.lastAttemptMillis != null && !history.lastAttemptOk && nowMillis - since > CHECKIN_FAILING_AFTER_MILLIS) {
        add(
            ProtectionNotice(
                NOTICE_CHECKIN_FAILING, "Check-ins are failing",
                "The server has not accepted a report from this phone for more than 3 hours. Open homeshield to see why.",
            ),
        )
    }
}

/** Which notices to raise and which to take down, so each shows once and goes when its cause does. */
data class NoticeChanges(val raise: List<ProtectionNotice>, val cancel: Set<String>, val showing: Set<String>)

fun noticeChanges(shown: Set<String>, wanted: List<ProtectionNotice>): NoticeChanges {
    val wantedIds = wanted.map { it.id }.toSet()
    return NoticeChanges(
        raise = wanted.filter { it.id !in shown },
        cancel = shown - wantedIds,
        showing = wantedIds,
    )
}
