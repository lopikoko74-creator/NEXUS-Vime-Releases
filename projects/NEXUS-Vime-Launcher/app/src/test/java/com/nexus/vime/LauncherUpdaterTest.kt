package com.nexus.vime

import org.junit.Assert.assertEquals
import org.junit.Test

class LauncherUpdaterTest {
    @Test
    fun comparesNumericComponentsRatherThanText() {
        assertEquals(1, LauncherUpdater.compareVersions("0.6.10", "0.6.9"))
        assertEquals(-1, LauncherUpdater.compareVersions("0.6.3", "0.7.0"))
        assertEquals(0, LauncherUpdater.compareVersions("1.2.0", "1.2"))
    }

    @Test
    fun stableReleaseIsNewerThanItsPrerelease() {
        assertEquals(1, LauncherUpdater.compareVersions("0.6.3", "0.6.3-rc.2"))
        assertEquals(-1, LauncherUpdater.compareVersions("0.6.3-beta.2", "0.6.3"))
    }

    @Test
    fun comparesPrereleaseIdentifiersBySemverRules() {
        assertEquals(-1, LauncherUpdater.compareVersions("1.0.0-alpha.2", "1.0.0-alpha.10"))
        assertEquals(-1, LauncherUpdater.compareVersions("1.0.0-alpha", "1.0.0"))
        assertEquals(1, LauncherUpdater.compareVersions("1.0.0-alpha.1", "1.0.0-alpha"))
    }

    @Test
    fun ignoresBuildMetadataWhenComparingVersions() {
        assertEquals(0, LauncherUpdater.compareVersions("1.2.3+build.7", "1.2.3+build.8"))
    }
}

