package dev.homeshield.app.posture

/**
 * An intent action that opens a Settings page. [packageName] limits it to one
 * app, for actions that are not part of Android itself.
 */
data class SettingsTarget(val action: String, val packageName: String? = null)

/**
 * Where a setting lives: the path to read out to a person, and the pages to
 * try opening, most specific first. The launcher falls back to the main
 * Settings page when none of them exists on the phone.
 *
 * The action strings are those of `android.provider.Settings` and
 * `DevicePolicyManager`, written out so this file has no Android dependency.
 */
data class SettingsLink(val path: String, val targets: List<SettingsTarget>)

object SettingsLinks {
    private const val SECURITY = "android.settings.SECURITY_SETTINGS"
    private const val VPN = "android.settings.VPN_SETTINGS"
    private const val NETWORK = "android.settings.WIRELESS_SETTINGS"
    private const val DEVELOPER = "android.settings.APPLICATION_DEVELOPMENT_SETTINGS"
    private const val UNKNOWN_SOURCES = "android.settings.MANAGE_UNKNOWN_APP_SOURCES"
    private const val SYSTEM_UPDATE = "android.settings.SYSTEM_UPDATE_SETTINGS"
    private const val SET_NEW_PASSWORD = "android.app.action.SET_NEW_PASSWORD"

    /** Google Play services' own page for Play Protect. Not part of Android's public API. */
    private const val PLAY_PROTECT = "com.google.android.gms.settings.VERIFY_APPS_SETTINGS"
    private const val PLAY_SERVICES = "com.google.android.gms"

    /** The fallback the launcher adds after every link's own targets. */
    const val MAIN_SETTINGS = "android.settings.SETTINGS"

    val screenLock = SettingsLink(
        "Settings > Security & privacy > Device unlock > Screen lock",
        listOf(SettingsTarget(SET_NEW_PASSWORD), SettingsTarget(SECURITY)),
    )
    val vpn = SettingsLink(
        "Settings > Network & internet > VPN, then the gear next to WireGuard",
        listOf(SettingsTarget(VPN)),
    )
    val privateDns = SettingsLink(
        "Settings > Network & internet > Private DNS",
        listOf(SettingsTarget(NETWORK)),
    )
    val developerOptions = SettingsLink(
        "Settings > System > Developer options",
        listOf(SettingsTarget(DEVELOPER)),
    )
    val unknownSources = SettingsLink(
        "Settings > Apps > Special app access > Install unknown apps",
        listOf(SettingsTarget(UNKNOWN_SOURCES)),
    )
    val systemUpdate = SettingsLink(
        "Settings > System > Software updates",
        listOf(SettingsTarget(SYSTEM_UPDATE)),
    )
    val advancedProtection = SettingsLink(
        "Settings > Security & privacy > Advanced Protection",
        listOf(SettingsTarget(SECURITY)),
    )
    val playProtect = SettingsLink(
        "Play Store > your profile picture > Play Protect",
        listOf(SettingsTarget(PLAY_PROTECT, PLAY_SERVICES), SettingsTarget(SECURITY)),
    )
    val theftProtection = SettingsLink(
        "Settings > Security & privacy > Device unlock > Theft protection (or search Settings for \"Theft protection\")",
        listOf(SettingsTarget(SECURITY)),
    )
    val intrusionLogging = SettingsLink(
        "Settings > Security & privacy > Advanced Protection (or search Settings for \"Intrusion logging\")",
        listOf(SettingsTarget(SECURITY)),
    )
}
