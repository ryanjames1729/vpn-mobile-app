package dev.homeshield.app.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import dev.homeshield.app.posture.SettingsLink
import dev.homeshield.app.posture.SettingsLinks
import dev.homeshield.app.posture.SettingsTarget

/**
 * Opens the most specific Settings page the phone has for [link], falling
 * back to the main Settings page. Returns false only if nothing opened.
 *
 * Pass an activity as [context] so that Back returns to homeshield.
 */
fun openSettings(context: Context, link: SettingsLink): Boolean {
    for (target in link.targets + SettingsTarget(SettingsLinks.MAIN_SETTINGS)) {
        val intent = Intent(target.action)
        target.packageName?.let(intent::setPackage)
        target.data?.let { intent.data = it.toUri() }
        try {
            context.startActivity(intent)
            return true
        } catch (e: ActivityNotFoundException) {
            // This phone has no such page. Try the next one.
        } catch (e: SecurityException) {
            // The page exists but is not open to other apps. Try the next one.
        }
    }
    return false
}
