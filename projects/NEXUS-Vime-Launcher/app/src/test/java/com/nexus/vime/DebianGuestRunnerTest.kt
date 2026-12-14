package com.nexus.vime

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DebianGuestRunnerTest {
    @Test
    fun acceptsActualGetconfGlibcVersionOutput() {
        assertTrue(DebianGuestRunner.isGlibcVersionLine("glibc 2.36"))
        assertTrue(DebianGuestRunner.isGlibcVersionLine("glibc 2.39"))
    }

    @Test
    fun acceptsDocumentedAlternativeAndRejectsFalsePositives() {
        assertTrue(DebianGuestRunner.isGlibcVersionLine("GNU libc 2.36"))
        assertFalse(DebianGuestRunner.isGlibcVersionLine("GNU libc"))
        assertFalse(DebianGuestRunner.isGlibcVersionLine("musl 1.2.5"))
        assertFalse(DebianGuestRunner.isGlibcVersionLine("glibc unknown"))
    }
}

