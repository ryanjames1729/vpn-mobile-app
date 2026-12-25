package dev.homeshield.app.audit

import dev.homeshield.app.audit.FakeInstalledApps.Companion.adb
import dev.homeshield.app.audit.FakeInstalledApps.Companion.allowed
import dev.homeshield.app.audit.FakeInstalledApps.Companion.play
import dev.homeshield.app.device.Read
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NewAppsTest {
    private fun compared(previous: Set<String>?, current: Set<String>) =
        NewApps.compare(previous, current) as NewApps.Outcome.Compared

    @Test
    fun `the first look is a baseline and reports nothing`() {
        val outcome = compared(null, setOf("a", "b", "c"))
        assertEquals(emptySet<String>(), outcome.added)
        assertEquals(setOf("a", "b", "c"), outcome.store)
    }

    @Test
    fun `an installed app is new once`() {
        val first = compared(setOf("a", "b"), setOf("a", "b", "c"))
        assertEquals(setOf("c"), first.added)
        assertEquals(emptySet<String>(), compared(first.store, setOf("a", "b", "c")).added)
    }

    @Test
    fun `an update is not new, a removal is not new, a reinstall is`() {
        assertEquals(emptySet<String>(), compared(setOf("a", "b"), setOf("a", "b")).added)

        val removed = compared(setOf("a", "b"), setOf("a"))
        assertEquals(emptySet<String>(), removed.added)
        assertEquals(setOf("a"), removed.store)
        assertEquals(setOf("b"), compared(removed.store, setOf("a", "b")).added)
    }

    @Test
    fun `an empty stored list is a real list, not a first look`() {
        assertEquals(setOf("a"), compared(emptySet(), setOf("a")).added)
    }

    @Test
    fun `a list less than half as long as the last one is not believed`() {
        val previous = (1..100).map { "app$it" }.toSet()
        assertEquals(NewApps.Outcome.Implausible, NewApps.compare(previous, previous.take(49).toSet()))
        assertEquals(NewApps.Outcome.Implausible, NewApps.compare(previous, emptySet()))
        // Exactly half is still accepted: a big clear-out is possible.
        assertTrue(NewApps.compare(previous, previous.take(50).toSet()) is NewApps.Outcome.Compared)
    }

    private fun snapshot(vararg apps: RawApp, accessibility: Set<String> = emptySet()) =
        audit(FakeInstalledApps(apps = Read.Ok(apps.toList()), accessibilityApi = Read.Ok(accessibility)))

    @Test
    fun `nothing new means no notice`() {
        assertNull(NewApps.notice(emptySet(), snapshot(play("a"))))
    }

    @Test
    fun `one new app is named with where it came from and what it holds`() {
        val tool = adb("tool", mapOf(AccessKind.OVERLAY to allowed()))
        val notice = NewApps.notice(setOf("org.side.tool"), snapshot(play("a"), tool, accessibility = setOf("org.side.tool")))!!

        assertEquals("New app installed: Tool", notice.title)
        assertEquals(
            listOf("Tool (org.side.tool). Sideloaded: installed from a computer over adb. Has: accessibility, display over other apps."),
            notice.lines,
        )
    }

    @Test
    fun `an ordinary play install says so and claims no access`() {
        val notice = NewApps.notice(setOf("com.example.game"), snapshot(play("game")))!!
        assertEquals(listOf("Game (com.example.game). From the Play Store."), notice.lines)
    }

    @Test
    fun `several new apps make one notice, sideloaded and privileged ones first`() {
        val apps = arrayOf(
            play("zeta"), play("alpha"), adb("tool"),
            play("reader", mapOf(AccessKind.ALL_FILES to allowed())),
        )
        val notice = NewApps.notice(apps.map { it.packageName }.toSet(), snapshot(*apps))!!

        assertEquals("4 new apps installed", notice.title)
        assertEquals(listOf("Tool", "Reader", "Alpha", "Zeta"), notice.lines.map { it.substringBefore(" (") })
    }

    @Test
    fun `a long list is cut and says how many more`() {
        val apps = (1..8).map { play("app$it") }.toTypedArray()
        val notice = NewApps.notice(apps.map { it.packageName }.toSet(), snapshot(*apps))!!

        assertEquals("8 new apps installed", notice.title)
        assertEquals(NewApps.MAX_LISTED + 1, notice.lines.size)
        assertEquals("and 3 more. Open homeshield to see them all.", notice.lines.last())
    }

    @Test
    fun `an app that vanished before it could be described is still named`() {
        val notice = NewApps.notice(setOf("gone.already"), snapshot(play("a")))!!
        assertEquals("New app installed: gone.already", notice.title)
        assertTrue(notice.lines.single().contains("no record"))
    }
}
