package dev.homeshield.app.checkin

import dev.homeshield.app.audit.AuditSnapshot
import dev.homeshield.app.audit.riskyApps
import dev.homeshield.app.net.Hs1
import dev.homeshield.app.posture.PostureReport
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The check-in payload, docs/ARCHITECTURE.md section 5.1. Everything the
 * phone tells the server is in these classes; nothing else leaves the phone.
 */
@Serializable
data class Report(
    val schema: Int,
    @SerialName("sent_at") val sentAt: Long,
    @SerialName("app_version") val appVersion: String,
    val android: AndroidInfo,
    val posture: Posture,
    val apps: Apps,
) {
    @Serializable
    data class AndroidInfo(val sdk: Int, @SerialName("security_patch") val securityPatch: String)

    @Serializable
    data class Posture(val score: Int, val items: List<Item>)

    @Serializable
    data class Item(val id: String, val state: String, val severity: String)

    @Serializable
    data class Apps(val total: Int, val risky: List<Risky>)

    @Serializable
    data class Risky(
        @SerialName("package") val packageName: String,
        val access: List<String>,
        /** Left out when [access] is empty. */
        @SerialName("access_basis") val accessBasis: String? = null,
        val source: String,
    )
}

private val json = Json { encodeDefaults = true; explicitNulls = false }

private val VERSION = Regex("^[A-Za-z0-9._+-]{1,64}$")
private val PATCH = Regex("^\\d{4}-\\d{2}-\\d{2}$")

/** The server keeps at most this many; a phone will not come near it. */
const val MAX_RISKY_APPS = 1000

/**
 * Builds the report from the last posture run and app audit.
 *
 * - The score is 0 when no item could be judged. The server needs a number,
 *   and a phone on which nothing can be read should look bad, not fine.
 * - [audit] is null when the app list could not be read. No apps are then
 *   named and the total is 0; nothing is invented.
 * - Only the 13 scored items are sent, by ID, state and severity. The
 *   sentences shown on screen stay on the phone.
 */
fun buildReport(
    posture: PostureReport,
    audit: AuditSnapshot?,
    appVersion: String,
    sdk: Int,
    securityPatch: String?,
    sentAt: Long,
): Report = Report(
    schema = 1,
    sentAt = sentAt,
    appVersion = appVersion.takeIf(VERSION::matches) ?: "unknown",
    android = Report.AndroidInfo(sdk, securityPatch?.takeIf(PATCH::matches) ?: "unknown"),
    posture = Report.Posture(
        score = posture.score.value ?: 0,
        items = posture.results.map { Report.Item(it.id, it.state.wire, it.severity.wire) },
    ),
    apps = Report.Apps(
        total = audit?.total ?: 0,
        risky = audit?.let(::riskyApps).orEmpty().take(MAX_RISKY_APPS)
            .map { Report.Risky(it.packageName, it.access, it.accessBasis, it.source) },
    ),
)

fun Report.toBytes(): ByteArray = json.encodeToString(Report.serializer(), this).toByteArray(Charsets.UTF_8)

/**
 * A fingerprint of what the server's alert rules look at: each item's state,
 * the score, and the apps named. Two reports with the same digest would tell
 * the server nothing new, so the time and the version are left out. Used to
 * decide whether a change is worth an immediate check-in.
 */
fun Report.changeDigest(): String {
    val text = buildString {
        append(posture.score).append('\n')
        posture.items.sortedBy { it.id }.forEach { append(it.id).append('=').append(it.state).append('\n') }
        apps.risky.sortedBy { it.packageName }.forEach {
            append(it.packageName).append(':').append(it.access.sorted().joinToString(",")).append('\n')
        }
    }
    return Hs1.sha256(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
