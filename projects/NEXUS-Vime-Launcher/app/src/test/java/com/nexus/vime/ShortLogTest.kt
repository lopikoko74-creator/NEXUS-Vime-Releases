package com.nexus.vime

import org.junit.Assert.assertTrue
import org.junit.Test

class ShortLogTest {
    @Test
    fun keepsGuiRuntimeProcessDiagnostics() {
        assertTrue(ShortLog.isImportant("WebKitNetworkProcess"))
        assertTrue(ShortLog.isImportant("vimeworld-launcher"))
        assertTrue(ShortLog.isImportant("BOX64_DYNAREC=0"))
        assertTrue(ShortLog.isImportant("NEXUS_VIME_PROCESS_TREE_BEGIN"))
    }
}

