package dev.homeshield.app.ui

import dev.homeshield.app.audit.AccessBasis
import dev.homeshield.app.audit.AccessKind
import dev.homeshield.app.audit.FakeInstalledApps
import dev.homeshield.app.audit.FakeInstalledApps.Companion.adb
import dev.homeshield.app.audit.FakeInstalledApps.Companion.allowed
import dev.homeshield.app.audit.FakeInstalledApps.Companion.defaultGranted
import dev.homeshield.app.audit.FakeInstalledApps.Companion.play
import dev.homeshield.app.audit.FakeInstalledApps.Companion.system
import dev.homeshield.app.audit.KindResult
import dev.homeshield.app.audit.buildAudit
import dev.homeshield.app.device.Read
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditTextTest {
    @Test
    fun `an unreadable kind never reads as none`() {
        for (kind in AccessKind.entries) {
            val result = KindResult(kind, AccessBasis.UNREADABLE, emptyList(), "Android would not let this app read it.")
            assertEquals("could not be read", countLabel(result))
            val message = kindMessage(result)!!
            assertTrue(message, message.startsWith("Check this one in Settings."))
            assertTrue(message, "None" !in message)
        }
    }

    @Test
    fun `an empty kind says none, with a caution for the two unconfirmed readings`() {
        for (kind in AccessKind.entries) {
            val message = kindMessage(KindResult(kind, AccessBasis.GRANTED, emptyList()))!!
            val unconfirmed = kind == AccessKind.ACCESSIBILITY || kind == AccessKind.DEVICE_ADMIN
            assertEquals(kind.name, unconfirmed, "not yet been confirmed" in message)
            assertTrue(kind.name, message.startsWith("None"))
            assertEquals("0 apps", countLabel(KindResult(kind, AccessBasis.GRANTED, emptyList())))
        }
    }

    @Test
    fun `a kind with apps needs no sentence unless the reading is weaker`() {
        assertNull(kindMessage(KindResult(AccessKind.OVERLAY, AccessBasis.GRANTED, listOf("a.b"))))
        assertEquals("1 app", countLabel(KindResult(AccessKind.OVERLAY, AccessBasis.GRANTED, listOf("a.b"))))

        val asked = KindResult(AccessKind.OVERLAY, AccessBasis.REQUESTED, listOf("a.b", "c.d"), "They are the apps that have asked for it.")
        assertEquals("2 asked", countLabel(asked))
        assertEquals("They are the apps that have asked for it.", kindMessage(asked))
    }

    @Test
    fun `every kind links to a settings page`() {
        for (kind in AccessKind.entries) {
            val link = linkFor(kind)
            assertTrue(kind.name, link.path.startsWith("Settings > ") && link.targets.isNotEmpty())
        }
        assertEquals(AccessKind.entries.size, AccessKind.entries.map { linkFor(it).path }.toSet().size)
    }

    private val phone = FakeInstalledApps(
        apps = Read.Ok(
            listOf(
                play("plain"), play("drawer", mapOf(AccessKind.OVERLAY to allowed())), adb("tool"),
                system("dialer", mapOf(AccessKind.OVERLAY to defaultGranted())), system("quiet"),
            ),
        ),
        notificationListeners = FakeInstalledApps.refused,
    )

    @Test
    fun `the summary counts installed, preinstalled, outside play and holders`() {
        val snapshot = (buildAudit(phone) as Read.Ok).value
        assertEquals(
            "3 installed by you or a store, 2 preinstalled. 1 not from the Play Store. 1 of the installed ones hold high-risk access.",
            summaryLine(snapshot),
        )
    }

    @Test
    fun `the log line carries counts and no app names`() {
        assertEquals(
            "audit finished apps=5 outside_play=1 access=[accessibility=0,device_admin=0,notification_listener=?," +
                "overlay=2,usage_access=0,all_files=0,install_packages=0]",
            auditLogLine(buildAudit(phone)),
        )
        assertEquals("audit finished unreadable", auditLogLine(FakeInstalledApps.refused))
    }
}
