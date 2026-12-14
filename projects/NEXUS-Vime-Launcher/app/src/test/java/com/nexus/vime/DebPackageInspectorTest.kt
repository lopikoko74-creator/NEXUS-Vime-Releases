package com.nexus.vime

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class DebPackageInspectorTest {
    @Test
    fun parsesUncompressedControlArchive() {
        val report = DebPackageInspector.inspect(ByteArrayInputStream(deb(controlTar(controlText))))
        assertEquals("vime-launcher", report.packageName)
        assertEquals("2.4.1", report.version)
        assertEquals("amd64", report.architecture)
        assertEquals("libc6 (>= 2.34), default-jre", report.depends)
        assertEquals("control.tar", report.controlArchive)
    }

    @Test
    fun parsesGzipControlArchive() {
        val compressed = ByteArrayOutputStream().also { out ->
            GZIPOutputStream(out).use { it.write(controlTar(controlText)) }
        }.toByteArray()
        val report = DebPackageInspector.inspect(ByteArrayInputStream(deb(compressed, "control.tar.gz")))
        assertEquals("vime-launcher", report.packageName)
        assertEquals("amd64", report.architecture)
        assertEquals("control.tar.gz", report.controlArchive)
    }

    @Test
    fun rejectsNonDebInput() {
        assertThrows(IllegalArgumentException::class.java) {
            DebPackageInspector.inspect(ByteArrayInputStream("not a deb".toByteArray()))
        }
    }

    private fun deb(control: ByteArray, memberName: String = "control.tar"): ByteArray {
        val output = ByteArrayOutputStream()
        output.write("!<arch>\n".toByteArray(StandardCharsets.US_ASCII))
        val name = "$memberName/"
        val header = buildString {
            append(name.padEnd(16))
            append("0".padEnd(12))
            append("0".padEnd(6))
            append("0".padEnd(6))
            append("100644".padEnd(8))
            append(control.size.toString().padEnd(10))
            append("`\n")
        }.toByteArray(StandardCharsets.US_ASCII)
        require(header.size == 60)
        output.write(header)
        output.write(control)
        if (control.size % 2 != 0) output.write(10)
        return output.toByteArray()
    }

    private fun controlTar(text: String): ByteArray {
        val content = text.toByteArray(StandardCharsets.UTF_8)
        val header = ByteArray(512)
        val name = "control".toByteArray(StandardCharsets.US_ASCII)
        name.copyInto(header, 0)
        val size = content.size.toString(8).padStart(11, '0') + "\u0000"
        size.toByteArray(StandardCharsets.US_ASCII).copyInto(header, 124)
        header[156] = '0'.code.toByte()
        val checksumField = "        ".toByteArray(StandardCharsets.US_ASCII)
        checksumField.copyInto(header, 148)
        val checksum = header.sumOf { it.toInt() and 0xff }
        val checksumText = checksum.toString(8).padStart(6, '0') + "\u0000 "
        checksumText.toByteArray(StandardCharsets.US_ASCII).copyInto(header, 148)
        val output = ByteArrayOutputStream()
        output.write(header)
        output.write(content)
        repeat((512 - content.size % 512) % 512) { output.write(0) }
        output.write(ByteArray(1024))
        return output.toByteArray()
    }

    private val controlText = """
        Package: vime-launcher
        Version: 2.4.1
        Architecture: amd64
        Depends: libc6 (>= 2.34), default-jre
        Maintainer: NEXUS test
        Description: Synthetic package for parser unit tests
    """.trimIndent() + "\n"
}

