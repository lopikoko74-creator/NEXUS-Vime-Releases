package com.nexus.vime

import org.junit.Assert.assertEquals
import org.junit.Test

class DebianRootfsProvisionerTest {
    @Test
    fun preservesAlreadyRootedDebianPaths() {
        assertEquals("etc/os-release", DebianRootfsProvisioner.rootfsRelativePath("./etc/os-release"))
        assertEquals("usr/bin/dpkg", DebianRootfsProvisioner.rootfsRelativePath("usr/bin/dpkg"))
    }

    @Test
    fun stripsSingleOrMultipleArchiveWrapperDirectories() {
        assertEquals("etc/os-release", DebianRootfsProvisioner.rootfsRelativePath("rootfs/etc/os-release"))
        assertEquals("usr/bin/dpkg", DebianRootfsProvisioner.rootfsRelativePath("debian/bookworm/rootfs/usr/bin/dpkg"))
    }

    @Test
    fun retainsNonRootfsTopLevelEntriesAndRejectsTraversal() {
        assertEquals(".hidden-file", DebianRootfsProvisioner.rootfsRelativePath(".hidden-file"))
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            DebianRootfsProvisioner.rootfsRelativePath("wrapper/../etc/passwd")
        }
    }
}

