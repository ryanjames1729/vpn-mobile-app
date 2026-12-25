package dev.homeshield.app.posture.checks

import dev.homeshield.app.posture.Finding
import dev.homeshield.app.posture.LockComplexity
import dev.homeshield.app.posture.PhoneState
import dev.homeshield.app.posture.PostureCheck
import dev.homeshield.app.posture.SettingsLinks
import dev.homeshield.app.posture.Severity
import dev.homeshield.app.posture.fail
import dev.homeshield.app.posture.orUnknown
import dev.homeshield.app.posture.pass

class LockScreenSetCheck : PostureCheck {
    override val id = "lock_screen_set"
    override val title = "Screen lock"
    override val severity = Severity.CRITICAL
    override val why = "Without a screen lock, anyone holding the phone can open it, and its storage is not protected by a secret."
    override val link = SettingsLinks.screenLock

    override fun evaluate(phone: PhoneState): Finding = phone.deviceSecure().orUnknown { secure ->
        if (secure) pass("A PIN, pattern or password is set.")
        else fail("No PIN, pattern or password is set.")
    }
}

class LockStrengthCheck : PostureCheck {
    override val id = "lock_strength"
    override val title = "Screen lock strength"
    override val severity = Severity.HIGH
    override val why = "A pattern or a simple PIN can be guessed or seen over a shoulder."
    override val link = SettingsLinks.screenLock

    override fun evaluate(phone: PhoneState): Finding = phone.lockComplexity().orUnknown { complexity ->
        when (complexity) {
            LockComplexity.HIGH -> pass("Android rates the lock as strong: a PIN of 8 or more digits, or a password of 6 or more characters.")
            LockComplexity.MEDIUM -> pass("Android rates the lock as medium: a PIN with no repeating or ordered digits, or a password.")
            LockComplexity.LOW -> fail("Android rates the lock as weak: a pattern, or a PIN with repeating or ordered digits such as 1111 or 1234.")
            LockComplexity.NONE -> fail("No PIN, pattern or password is set.")
        }
    }
}
