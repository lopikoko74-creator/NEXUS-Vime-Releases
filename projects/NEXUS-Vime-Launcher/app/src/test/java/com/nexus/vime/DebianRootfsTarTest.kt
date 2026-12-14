package com.nexus.vime

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarConstants
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DebianRootfsTarTest {
    @Test
    fun preservesDotRootPathsAndPaxLongNames() {
        val longPath = "./usr/share/doc/nexus/" + "component-".repeat(22) + "metadata.txt"
        val bytes = archive(
            "./etc/os-release" to "PRETTY_NAME=Debian".toByteArray(),
            "./bin/sh" to "shell".toByteArray(),
            longPath to "pax-long-path".toByteArray()
        )
        val destination = Files.createTempDirectory("nexus-rootfs-tar").toFile()
        try {
            DebianRootfsProvisioner.extractTar(
                bytes.inputStream(), destination, AtomicBoolean(false)
            )
            assertEquals("PRETTY_NAME=Debian", File(destination, "etc/os-release").readText())
            assertEquals("shell", File(destination, "bin/sh").readText())
            assertEquals("pax-long-path", File(destination, longPath.removePrefix("./")).readText())
            assertFalse(File(destination, "os-release").exists())
            assertTrue(File(destination, "etc").isDirectory)
        } finally {
            destination.deleteRecursively()
        }
    }

    @Test
    fun rejectsParentTraversal() {
        val bytes = archive("../escape.txt" to "not allowed".toByteArray())
        val destination = Files.createTempDirectory("nexus-rootfs-traversal").toFile()
        try {
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                DebianRootfsProvisioner.extractTar(
                    bytes.inputStream(), destination, AtomicBoolean(false)
                )
            }
            assertFalse(File(destination.parentFile, "escape.txt").exists())
        } finally {
            destination.deleteRecursively()
        }
    }

    @Test
    fun normalizesRootDirectoryWithoutDroppingFirstRealDirectory() {
        assertEquals("", DebianRootfsProvisioner.normalizeTarPath("./"))
        assertEquals("etc/os-release", DebianRootfsProvisioner.normalizeTarPath("./etc/os-release"))
        assertEquals("usr/bin", DebianRootfsProvisioner.normalizeTarPath("usr//bin"))
    }

    @Test
    fun refusesToWriteThroughAnArchiveSymlink() {
        val destination = Files.createTempDirectory("nexus-rootfs-symlink").toFile()
        val outside = Files.createTempFile(destination.parentFile.toPath(), "nexus-rootfs-escape", ".txt").toFile()
        outside.writeText("keep-me")
        try {
            val bytes = ByteArrayOutputStream()
            TarArchiveOutputStream(bytes).use { tar ->
                val link = TarArchiveEntry("link", TarConstants.LF_SYMLINK)
                link.linkName = "../${outside.name}"
                tar.putArchiveEntry(link)
                tar.closeArchiveEntry()

                val duplicate = TarArchiveEntry("link")
                val payload = "must-not-overwrite".toByteArray()
                duplicate.size = payload.size.toLong()
                tar.putArchiveEntry(duplicate)
                tar.write(payload)
                tar.closeArchiveEntry()
            }
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                DebianRootfsProvisioner.extractTar(bytes.toByteArray().inputStream(), destination, AtomicBoolean(false))
            }
            assertEquals("keep-me", outside.readText())
        } finally {
            destination.deleteRecursively()
            outside.delete()
        }
    }

    private fun archive(vararg entries: Pair<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        TarArchiveOutputStream(output).use { tar ->
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
            for ((name, data) in entries) {
                val entry = TarArchiveEntry(name)
                entry.size = data.size.toLong()
                tar.putArchiveEntry(entry)
                tar.write(data)
                tar.closeArchiveEntry()
            }
        }
        return output.toByteArray()
    }
}

