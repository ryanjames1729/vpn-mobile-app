package dev.homeshield.app.posture.checks

import dev.homeshield.app.posture.Finding
import dev.homeshield.app.posture.PhoneState
import dev.homeshield.app.posture.PostureCheck
import dev.homeshield.app.posture.Read
import dev.homeshield.app.posture.SettingsLink
import dev.homeshield.app.posture.SettingsLinks
import dev.homeshield.app.posture.Severity
import dev.homeshield.app.posture.fail
import dev.homeshield.app.posture.orUnknown
import dev.homeshield.app.posture.pass
import dev.homeshield.app.posture.unknown
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit

class PatchAgeCheck : PostureCheck {
    override val id = "patch_age"
    override val title = "Security update"
    override val severity = Severity.HIGH
    override val why = "Security updates fix flaws that are already known to attackers."
    override val link = SettingsLinks.systemUpdate

    override fun evaluate(phone: PhoneState): Finding = phone.securityPatch().orUnknown { patch ->
        val date = try {
            LocalDate.parse(patch)
        } catch (e: DateTimeParseException) {
            return@orUnknown unknown("The patch level is not a date this app can read.")
        }
        val age = ChronoUnit.DAYS.between(date, phone.today())
        when {
            // A patch dated well after "today" means the phone's clock is
            // wrong, and then the age cannot be trusted in either direction.
            age < -MAX_DAYS_AHEAD -> unknown("The security update is dated $patch, after the phone's own date. Check the phone's date and time.")
            age <= MAX_AGE_DAYS -> pass("Security update of $patch, ${days(age.coerceAtLeast(0))} old.")
            else -> fail("Security update of $patch, ${days(age)} old. The limit is $MAX_AGE_DAYS days.")
        }
    }

    private fun days(n: Long) = if (n == 1L) "1 day" else "$n days"

    companion object {
        const val MAX_AGE_DAYS = 60L
        const val MAX_DAYS_AHEAD = 31L
    }
}

class AdvancedProtectionCheck : PostureCheck {
    override val id = "advanced_protection"
    override val title = "Advanced Protection"
    override val severity = Severity.HIGH
    override val why = "Advanced Protection switches on Android's strongest built-in defences together and stops them being turned off one by one."
    override val link = SettingsLinks.advancedProtection

    override fun evaluate(phone: PhoneState): Finding = phone.advancedProtection().orUnknown { on ->
        if (on) pass("Advanced Protection is on.") else fail("Advanced Protection is off.")
    }
}

/**
 * Android gives apps no way to read Play Protect's switch. The only reading
 * that counts is Advanced Protection, which keeps scanning on. Without it the
 * check stays "unknown", with a hint from a related setting.
 */
class PlayProtectCheck : PostureCheck {
    override val id = "play_protect"
    override val title = "Play Protect scanning"
    override val severity = Severity.MEDIUM
    override val why = "Play Protect scans installed apps for known malware."
    override val link = SettingsLinks.playProtect

    override fun evaluate(phone: PhoneState): Finding {
        val advanced = phone.advancedProtection()
        if (advanced is Read.Ok && advanced.value) {
            return pass("Advanced Protection is on, and it keeps Play Protect scanning on.")
        }
        val consent = phone.globalSetting(CONSENT_KEY)
        val hint = when ((consent as? Read.Ok)?.value) {
            "1" -> " A related setting suggests scanning is on, but that is a hint, not a reading."
            "-1" -> " A related setting suggests scanning may be off."
            else -> ""
        }
        return unknown("Android does not let apps read this switch.$hint")
    }

    private companion object {
        const val CONSENT_KEY = "package_verifier_user_consent"
    }
}

class RootIndicatorsCheck : PostureCheck {
    override val id = "root_indicators"
    override val title = "Signs of a modified system"
    override val severity = Severity.CRITICAL
    override val why = "On a rooted or modified system, none of the other protections can be relied on."
    override val link: SettingsLink? = null

    override fun evaluate(phone: PhoneState): Finding = phone.rootIndicators().orUnknown { found ->
        val signs = buildList {
            if (found.suBinaries > 0) add("a \"su\" program in ${found.suBinaries} system location(s)")
            if (found.testKeysBuild) add("a system image signed with test keys")
        }
        if (signs.isEmpty()) {
            pass("None of the common signs of rooting. This is a weak check: it cannot find a hidden change or spyware.")
        } else {
            fail("Found ${signs.joinToString(" and ")}.")
        }
    }
}
