package com.nexus.vime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuntimeReadinessTest {
    @Test
    fun reportsCurrentRuntimeEvidenceWithoutClaimingGameLaunch() {
        val report = RuntimeReadiness.assess(
            supportedAbis = listOf("arm64-v8a"),
            totalMemoryBytes = 4L * 1024L * 1024L * 1024L,
            availableMemoryBytes = 2L * 1024L * 1024L * 1024L,
            androidApi = 36
        )
        assertTrue(report.contains("Debian 12 Bookworm ARM64"))
        assertTrue(report.contains("OpenJDK 17 amd64"))
        assertTrue(report.contains("компактный 960×540"))
        assertTrue(report.contains("окно VimeWorld"))
        assertFalse(report.contains("Linux userspace: отсутствует"))
    }
}

