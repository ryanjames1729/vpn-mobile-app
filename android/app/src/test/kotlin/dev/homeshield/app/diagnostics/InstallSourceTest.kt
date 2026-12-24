package dev.homeshield.app.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallSourceTest {
    @Test
    fun `Play installs are Play, whatever else is reported`() {
        assertEquals(InstallSource.PLAY, classifyInstallSource(PLAY_STORE, PACKAGE_SOURCE_STORE, false))
        assertEquals(InstallSource.PLAY, classifyInstallSource(PLAY_STORE, PACKAGE_SOURCE_UNSPECIFIED, true))
    }

    @Test
    fun `adb installs are recognised by the shell installer`() {
        assertEquals(InstallSource.ADB, classifyInstallSource(ADB_SHELL, PACKAGE_SOURCE_UNSPECIFIED, false))
    }

    @Test
    fun `adb installs on Android 17 are recognised by the shell initiator`() {
        // What the Pixel reported for homeshield itself: no installer, shell as initiator, source OTHER.
        assertEquals(InstallSource.ADB, classifyInstallSource(null, PACKAGE_SOURCE_OTHER, false, ADB_SHELL))
        // The initiator does not outrank an installer of record, and never relabels a system app.
        assertEquals(InstallSource.PLAY, classifyInstallSource(PLAY_STORE, PACKAGE_SOURCE_STORE, false, ADB_SHELL))
        assertEquals(InstallSource.PREINSTALLED, classifyInstallSource(null, PACKAGE_SOURCE_UNSPECIFIED, true, ADB_SHELL))
        assertEquals(InstallSource.UNKNOWN, classifyInstallSource(null, PACKAGE_SOURCE_OTHER, false, "com.some.app"))
    }

    @Test
    fun `the system package installer means a local file`() {
        assertEquals(
            InstallSource.LOCAL_FILE,
            classifyInstallSource("com.google.android.packageinstaller", PACKAGE_SOURCE_UNSPECIFIED, false),
        )
        assertEquals(
            InstallSource.LOCAL_FILE,
            classifyInstallSource("com.android.packageinstaller", PACKAGE_SOURCE_OTHER, false),
        )
    }

    @Test
    fun `a declared file source wins over an unfamiliar installer`() {
        assertEquals(InstallSource.LOCAL_FILE, classifyInstallSource("com.some.browser", PACKAGE_SOURCE_DOWNLOADED_FILE, false))
        assertEquals(InstallSource.LOCAL_FILE, classifyInstallSource(null, PACKAGE_SOURCE_LOCAL_FILE, false))
    }

    @Test
    fun `another installer is another store`() {
        assertEquals(InstallSource.OTHER_STORE, classifyInstallSource("org.fdroid.fdroid", PACKAGE_SOURCE_STORE, false))
        assertEquals(InstallSource.OTHER_STORE, classifyInstallSource("com.sec.android.app.samsungapps", PACKAGE_SOURCE_UNSPECIFIED, true))
    }

    @Test
    fun `no installer on a system app is preinstalled`() {
        assertEquals(InstallSource.PREINSTALLED, classifyInstallSource(null, PACKAGE_SOURCE_UNSPECIFIED, true))
    }

    @Test
    fun `no installer on a user app is unknown`() {
        assertEquals(InstallSource.UNKNOWN, classifyInstallSource(null, PACKAGE_SOURCE_UNSPECIFIED, false))
    }

    @Test
    fun `sideloaded covers files, adb and unknown, and nothing else`() {
        assertTrue(InstallSource.LOCAL_FILE.isSideloaded())
        assertTrue(InstallSource.ADB.isSideloaded())
        assertTrue(InstallSource.UNKNOWN.isSideloaded())
        assertFalse(InstallSource.PLAY.isSideloaded())
        assertFalse(InstallSource.OTHER_STORE.isSideloaded())
        assertFalse(InstallSource.PREINSTALLED.isSideloaded())
    }
}
