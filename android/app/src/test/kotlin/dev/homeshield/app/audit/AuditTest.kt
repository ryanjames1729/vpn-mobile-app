package dev.homeshield.app.audit

import dev.homeshield.app.audit.FakeInstalledApps.Companion.adb
import dev.homeshield.app.audit.FakeInstalledApps.Companion.allowed
import dev.homeshield.app.audit.FakeInstalledApps.Companion.byChrome
import dev.homeshield.app.audit.FakeInstalledApps.Companion.defaultGranted
import dev.homeshield.app.audit.FakeInstalledApps.Companion.defaultNotGranted
import dev.homeshield.app.audit.FakeInstalledApps.Companion.fromFile
import dev.homeshield.app.audit.FakeInstalledApps.Companion.play
import dev.homeshield.app.audit.FakeInstalledApps.Companion.refused
import dev.homeshield.app.audit.FakeInstalledApps.Companion.refusedOp
import dev.homeshield.app.audit.FakeInstalledApps.Companion.switchedOff
import dev.homeshield.app.audit.FakeInstalledApps.Companion.system
import dev.homeshield.app.device.OpMode
import dev.homeshield.app.device.Read
import dev.homeshield.app.device.appOpGrantsAccess
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AuditTest {
    @Test
    fun `access is held when allowed, or on default with the permission granted`() {
        assertTrue(appOpGrantsAccess(OpMode.ALLOWED, permissionGranted = false))
        assertTrue(appOpGrantsAccess(OpMode.ALLOWED, permissionGranted = true))
        assertTrue(appOpGrantsAccess(OpMode.DEFAULT, permissionGranted = true))
        assertFalse(appOpGrantsAccess(OpMode.DEFAULT, permissionGranted = false))
        assertFalse(appOpGrantsAccess(OpMode.ERRORED, permissionGranted = true))
        assertFalse(appOpGrantsAccess(OpMode.IGNORED, permissionGranted = true))
        assertFalse(appOpGrantsAccess(99, permissionGranted = true))
    }

    @Test
    fun `each app-op kind lists exactly the apps that hold it`() {
        for (kind in APP_OP_KINDS) {
            val phone = FakeInstalledApps(
                apps = Read.Ok(
                    listOf(
                        play("allowed", mapOf(kind to allowed())),
                        system("preloaded", mapOf(kind to defaultGranted())),
                        play("asked", mapOf(kind to defaultNotGranted())),
                        play("off", mapOf(kind to switchedOff())),
                        play("plain"),
                    ),
                ),
            )
            val result = audit(phone).kind(kind)
            assertEquals(kind.name, AccessBasis.GRANTED, result.basis)
            assertEquals(kind.name, listOf("com.android.preloaded", "com.example.allowed"), result.packages)
            assertNull(result.note)
            // Holding one kind says nothing about the others.
            for (other in APP_OP_KINDS - kind) {
                assertEquals(emptyList<String>(), audit(phone).kind(other).packages)
            }
        }
    }

    @Test
    fun `one refused app-op turns that kind into a list of apps that asked`() {
        val kind = AccessKind.OVERLAY
        val phone = FakeInstalledApps(
            apps = Read.Ok(
                listOf(
                    play("allowed", mapOf(kind to allowed(), AccessKind.ALL_FILES to allowed())),
                    play("asked", mapOf(kind to defaultNotGranted())),
                    play("hidden", mapOf(kind to refusedOp())),
                    play("plain"),
                ),
            ),
        )
        val snapshot = audit(phone)
        val result = snapshot.kind(kind)
        assertEquals(AccessBasis.REQUESTED, result.basis)
        assertEquals(listOf("com.example.allowed", "com.example.asked", "com.example.hidden"), result.packages)
        assertNotNull(result.note)
        // The refusal affects only the kind it happened in.
        assertEquals(AccessBasis.GRANTED, snapshot.kind(AccessKind.ALL_FILES).basis)
        assertEquals(listOf("com.example.allowed"), snapshot.kind(AccessKind.ALL_FILES).packages)
    }

    @Test
    fun `accessibility joins both ways of reading it`() {
        val phone = FakeInstalledApps(
            accessibilityApi = Read.Ok(setOf("com.example.reader")),
            accessibilitySetting = Read.Ok(setOf("com.example.reader", "com.example.hidden")),
        )
        val result = audit(phone).kind(AccessKind.ACCESSIBILITY)
        assertEquals(AccessBasis.GRANTED, result.basis)
        assertEquals(listOf("com.example.hidden", "com.example.reader"), result.packages)
        assertNull(result.note)
    }

    @Test
    fun `accessibility read one way only says the list may be short`() {
        val viaApi = audit(FakeInstalledApps(accessibilityApi = Read.Ok(setOf("a.b")), accessibilitySetting = refused))
            .kind(AccessKind.ACCESSIBILITY)
        assertEquals(AccessBasis.GRANTED, viaApi.basis)
        assertEquals(listOf("a.b"), viaApi.packages)
        assertTrue(viaApi.note!!.contains("may be short"))

        val viaSetting = audit(FakeInstalledApps(accessibilityApi = refused, accessibilitySetting = Read.Ok(setOf("c.d"))))
            .kind(AccessKind.ACCESSIBILITY)
        assertEquals(listOf("c.d"), viaSetting.packages)
        assertTrue(viaSetting.note!!.contains("may be short"))
    }

    @Test
    fun `a kind that cannot be read is unreadable, never empty`() {
        val phone = FakeInstalledApps(
            accessibilityApi = refused, accessibilitySetting = refused,
            deviceAdmins = refused, notificationListeners = refused,
        )
        val snapshot = audit(phone)
        for (kind in listOf(AccessKind.ACCESSIBILITY, AccessKind.DEVICE_ADMIN, AccessKind.NOTIFICATION_LISTENER)) {
            assertEquals(kind.name, AccessBasis.UNREADABLE, snapshot.kind(kind).basis)
            assertNotNull(kind.name, snapshot.kind(kind).note)
        }
    }

    @Test
    fun `device admins and notification listeners are listed as reported`() {
        val phone = FakeInstalledApps(
            deviceAdmins = Read.Ok(setOf("com.example.mdm")),
            notificationListeners = Read.Ok(setOf("com.example.watch", "com.example.auto")),
        )
        val snapshot = audit(phone)
        assertEquals(listOf("com.example.mdm"), snapshot.kind(AccessKind.DEVICE_ADMIN).packages)
        assertEquals(listOf("com.example.auto", "com.example.watch"), snapshot.kind(AccessKind.NOTIFICATION_LISTENER).packages)
        assertEquals(emptyList<String>(), snapshot.kind(AccessKind.ACCESSIBILITY).packages)
    }

    @Test
    fun `every kind has a result`() {
        assertEquals(AccessKind.entries.toSet(), audit(FakeInstalledApps()).kinds.map { it.kind }.toSet())
    }

    @Test
    fun `the whole audit fails when the app list cannot be read`() {
        assertTrue(buildAudit(FakeInstalledApps(apps = refused)) is Read.Refused)
    }

    @Test
    fun `component lists are reduced to package names`() {
        assertEquals(emptySet<String>(), packagesOfComponents(null))
        assertEquals(emptySet<String>(), packagesOfComponents(""))
        assertEquals(
            setOf("com.example.a", "com.example.b"),
            packagesOfComponents("com.example.a/.Service:com.example.b/com.example.b.Other::com.example.a/.Second"),
        )
    }

    @Test
    fun `an app's own name is cut to one short plain line`() {
        assertEquals("Maps", cleanLabel("Maps", "a.b"))
        assertEquals("a.b", cleanLabel("", "a.b"))
        assertEquals("a.b", cleanLabel(null, "a.b"))
        assertEquals("a.b", cleanLabel(" \n\t ", "a.b"))
        // A name must not be able to pose as a second line, or reverse the text after it.
        assertEquals("Update From the Play Store", cleanLabel("Update\n\nFrom the\u00a0Play\u2028Store", "a.b"))
        assertEquals("gpj.exe", cleanLabel("\u202egpj.exe\u200b", "a.b"))
        // Letters of other scripts and emoji are kept.
        assertEquals("Caf\u00e9 \u5730\u56f3 \ud83d\ude00", cleanLabel("Caf\u00e9 \u5730\u56f3 \ud83d\ude00", "a.b"))

        val long = cleanLabel("x".repeat(200), "a.b")
        assertEquals(MAX_LABEL_LENGTH, long.length)
        assertTrue(long.endsWith("\u2026"))
        assertEquals("y".repeat(MAX_LABEL_LENGTH), cleanLabel("y".repeat(MAX_LABEL_LENGTH), "a.b"))
    }

    @Test
    fun `names are cleaned before they reach the screen or a notification`() {
        val hostile = adb("tool").copy(label = "Tool\nFrom the Play Store")
        val odd = byChrome("x").let { it.copy(install = it.install!!.copy(installerLabel = "Chrome\n(com.android.vending)")) }
        val snapshot = audit(FakeInstalledApps(apps = Read.Ok(listOf(hostile, odd))))

        assertEquals("Tool From the Play Store", snapshot.apps.getValue("org.side.tool").label)
        val notice = NewApps.notice(setOf("org.side.tool"), snapshot)!!
        assertEquals(1, notice.lines.size)
        assertFalse(notice.title.contains('\n') || notice.lines.single().contains('\n'))
        assertEquals(
            "Not from Play: installed by Chrome (com.android.vending) (com.android.chrome)",
            describeSource(snapshot.apps.getValue("org.web.x")),
        )
    }

    @Test
    fun `apps outside play are named with their installer, sideloaded first`() {
        val phone = FakeInstalledApps(
            apps = Read.Ok(listOf(play("store"), system("phone"), byChrome("webapp"), adb("tool"), fromFile("apk"))),
        )
        val snapshot = audit(phone)
        assertEquals(listOf("org.file.apk", "org.side.tool", "org.web.webapp"), snapshot.outsidePlay.map { it.packageName })
        assertEquals(5, snapshot.total)
        assertEquals(1, snapshot.preinstalled)

        val described = snapshot.outsidePlay.associate { it.packageName to describeSource(it) }
        assertEquals("Sideloaded: installed from a file", described["org.file.apk"])
        assertEquals("Sideloaded: installed from a computer over adb", described["org.side.tool"])
        assertEquals("Not from Play: installed by Chrome (com.android.chrome)", described["org.web.webapp"])
        assertEquals("From the Play Store", describeSource(snapshot.apps.getValue("com.example.store")))
        assertEquals("Preinstalled", describeSource(snapshot.apps.getValue("com.android.phone")))
    }

    @Test
    fun `an installer without a readable name is shown by its package name`() {
        val app = byChrome("x").let { it.copy(install = it.install!!.copy(installerLabel = null)) }
        val snapshot = audit(FakeInstalledApps(apps = Read.Ok(listOf(app))))
        assertEquals("Not from Play: installed by com.android.chrome", describeSource(snapshot.apps.getValue("org.web.x")))
    }

    @Test
    fun `an app whose source cannot be read is treated as unknown, not as from play`() {
        val user = play("mystery").copy(install = null)
        val preloaded = system("core").copy(install = null)
        val snapshot = audit(FakeInstalledApps(apps = Read.Ok(listOf(user, preloaded))))

        assertEquals(InstallSource.UNKNOWN, snapshot.apps.getValue("com.example.mystery").source)
        assertEquals(InstallSource.PREINSTALLED, snapshot.apps.getValue("com.android.core").source)
        assertEquals(2, snapshot.sourceFailures)
        assertEquals(listOf("com.example.mystery"), snapshot.outsidePlay.map { it.packageName })
    }

    @Test
    fun `recently installed leaves out preinstalled apps and old ones`() {
        val phone = FakeInstalledApps(
            apps = Read.Ok(
                listOf(
                    play("old", installedAt = 100), play("new", installedAt = 900), adb("newest", installedAt = 950),
                    system("phone").copy(firstInstalledMillis = 990),
                ),
            ),
        )
        assertEquals(listOf("org.side.newest", "com.example.new"), audit(phone).installedSince(500).map { it.packageName })
        assertEquals(listOf("com.example.new"), audit(phone).installedSince(900).filter { it.source == InstallSource.PLAY }.map { it.packageName })
    }

    @Test
    fun `a check-in names only apps with access or from outside play`() {
        val phone = FakeInstalledApps(
            apps = Read.Ok(
                listOf(
                    play("plain"),
                    play("drawer", mapOf(AccessKind.OVERLAY to allowed(), AccessKind.ALL_FILES to allowed())),
                    system("quiet"),
                    system("dialer", mapOf(AccessKind.OVERLAY to defaultGranted())),
                    adb("tool"),
                    byChrome("webapp"),
                ),
            ),
            accessibilityApi = Read.Ok(setOf("com.example.drawer")),
        )
        val risky = riskyApps(audit(phone))

        assertEquals(
            listOf(
                RiskyApp("com.android.dialer", listOf("overlay"), "granted", "preinstalled"),
                RiskyApp("com.example.drawer", listOf("accessibility", "all_files", "overlay"), "granted", "play"),
                RiskyApp("org.side.tool", emptyList(), null, "adb"),
                RiskyApp("org.web.webapp", emptyList(), null, "other_installer"),
            ),
            risky,
        )
    }

    @Test
    fun `an app listed only because it asked is reported as requested`() {
        val phone = FakeInstalledApps(
            apps = Read.Ok(
                listOf(
                    play("asked", mapOf(AccessKind.USAGE_ACCESS to refusedOp())),
                    play("mixed", mapOf(AccessKind.USAGE_ACCESS to allowed(), AccessKind.OVERLAY to allowed())),
                ),
            ),
        )
        val risky = riskyApps(audit(phone)).associateBy { it.packageName }
        assertEquals("requested", risky.getValue("com.example.asked").accessBasis)
        // One basis per app: if any kind is only "asked", the entry says so.
        assertEquals("requested", risky.getValue("com.example.mixed").accessBasis)
        assertEquals(listOf("overlay", "usage_access"), risky.getValue("com.example.mixed").access)
    }

    @Test
    fun `an unreadable kind contributes nothing to a check-in`() {
        val phone = FakeInstalledApps(apps = Read.Ok(listOf(play("plain"))), accessibilityApi = refused, accessibilitySetting = refused)
        assertEquals(emptyList<RiskyApp>(), riskyApps(audit(phone)))
    }

    @Test
    fun `words sent to the server fit what it accepts`() {
        // server/api/internal/httpapi/report.go
        val ident = Regex("^[a-z0-9_]{1,64}$")
        for (kind in AccessKind.entries) assertTrue(kind.name, ident.matches(kind.wire))
        for (source in InstallSource.entries) assertTrue(source.name, ident.matches(source.wire))
        assertEquals(AccessKind.entries.size, AccessKind.entries.map { it.wire }.toSet().size)
        assertEquals(setOf("granted", "requested", null), AccessBasis.entries.map { it.wire }.toSet())
        // The seven kinds of must-have 3 in SCOPE.md, by the names the architecture document uses.
        assertEquals(
            setOf("accessibility", "device_admin", "notification_listener", "overlay", "usage_access", "all_files", "install_packages"),
            AccessKind.entries.map { it.wire }.toSet(),
        )
    }
}
