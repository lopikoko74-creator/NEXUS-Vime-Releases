package com.nexus.vime

import android.os.Build
import org.tukaani.xz.XZInputStream
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.util.Locale
import java.util.zip.GZIPInputStream

data class DebReport(
    val packageName: String?,
    val version: String?,
    val architecture: String?,
    val maintainer: String?,
    val depends: String?,
    val description: String?,
    val controlArchive: String,
    val compatibility: String
) {
    fun asText(): String = buildString {
        appendLine("Пакет: ${packageName ?: "не указан"}")
        appendLine("Версия: ${version ?: "не указана"}")
        appendLine("Архитектура DEB: ${architecture ?: "не указана"}")
        appendLine("Архитектуры Android: ${Build.SUPPORTED_ABIS.joinToString()}")
        appendLine("Контрольный архив: $controlArchive")
        appendLine()
        appendLine("Проверка архитектуры: $compatibility")
        appendLine()
        appendLine("Зависимости:")
        appendLine(depends ?: "Не указаны")
        appendLine()
        appendLine("Сопровождающий: ${maintainer ?: "не указан"}")
        appendLine()
        appendLine("Описание:")
        appendLine(description ?: "Не указано")
        appendLine()
        append("Это анализ метаданных. Установка и запуск DEB пока не выполняются.")
    }
}

object DebPackageInspector {
    private const val MAX_CONTROL_ARCHIVE = 48 * 1024 * 1024
    private val arMagic = "!<arch>\n".toByteArray(Charsets.US_ASCII)

    fun inspect(input: InputStream): DebReport {
        val magic = readExact(input, 8)
        require(magic.contentEquals(arMagic)) { "Файл не является Debian-пакетом формата ar (.deb)." }

        var controlBytes: ByteArray? = null
        var controlName: String? = null

        while (true) {
            val header = readMaybeExact(input, 60) ?: break
            require(header[58] == 0x60.toByte() && header[59] == 0x0A.toByte()) {
                "Повреждён заголовок архива DEB."
            }
            val rawName = String(header, 0, 16, Charsets.US_ASCII).trim()
            val memberName = rawName.removeSuffix("/")
            val sizeText = String(header, 48, 10, Charsets.US_ASCII).trim()
            val memberSize = sizeText.toLongOrNull() ?: error("Некорректный размер секции DEB.")
            require(memberSize >= 0) { "Некорректный размер секции DEB." }

            if (memberName.startsWith("control.tar")) {
                require(memberSize <= MAX_CONTROL_ARCHIVE) { "Контрольный архив слишком большой для безопасного анализа." }
                controlBytes = readExact(input, memberSize.toInt())
                controlName = memberName
                if (memberSize % 2L != 0L) skipExact(input, 1)
                break
            } else {
                skipExact(input, memberSize)
                if (memberSize % 2L != 0L) skipExact(input, 1)
            }
        }

        val archive = controlBytes ?: error("В DEB не найден control.tar.*. Возможно, пакет повреждён или имеет нестандартную структуру.")
        val archiveName = controlName ?: error("Не удалось определить имя контрольного архива.")
        val controlTar = when {
            archiveName.endsWith(".gz") -> GZIPInputStream(ByteArrayInputStream(archive)).use { readBounded(it) }
            archiveName.endsWith(".xz") -> XZInputStream(ByteArrayInputStream(archive)).use { readBounded(it) }
            archiveName.endsWith(".zst") -> error("Обнаружен control.tar.zst. Этот формат пока не поддержан анализатором.")
            archiveName == "control.tar" -> archive
            else -> error("Неизвестный формат контрольного архива: $archiveName")
        }
        require(controlTar.size <= MAX_CONTROL_ARCHIVE) { "Распакованный контрольный архив превышает лимит." }
        val controlText = extractControlFile(controlTar)
        val fields = parseDeb822(controlText)
        val architecture = fields["Architecture"]
        val compatibility = assessArchitecture(architecture)

        return DebReport(
            packageName = fields["Package"],
            version = fields["Version"],
            architecture = architecture,
            maintainer = fields["Maintainer"],
            depends = fields["Depends"],
            description = fields["Description"],
            controlArchive = archiveName,
            compatibility = compatibility
        )
    }

    private fun assessArchitecture(architecture: String?): String {
        if (architecture.isNullOrBlank()) return "Не удалось определить. В control отсутствует Architecture."
        val arch = architecture.lowercase(Locale.ROOT)
        return when (arch) {
            "arm64" -> "ARM64 совпадает с архитектурой процессора, если Android сообщает arm64-v8a. Но это НЕ означает, что Linux-бинарники запустятся в Android: остаются glibc, Java и графические зависимости."
            "amd64" -> "Пакет x86_64, а планшет использует ARM64. Нужна эмуляция x86_64; совместимость и производительность не гарантированы."
            "armhf", "armel" -> "32-битный ARM-пакет. Это не нативная архитектура arm64-v8a; запуск потребует отдельной совместимой среды."
            "all" -> "Пакет архитектурно независимый (all). Но его исполняемые зависимости могут иметь собственные ограничения."
            "i386" -> "Пакет 32-битный x86. Для ARM64 потребуется эмуляция."
            else -> "Архитектура '$architecture' не распознана анализатором. Нужна отдельная проверка."
        }
    }

    private fun readBounded(input: InputStream): ByteArray {
        val output = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            require(output.size().toLong() + count <= MAX_CONTROL_ARCHIVE) {
                "Распакованный контрольный архив превышает безопасный лимит."
            }
            output.write(buffer, 0, count)
        }
        return output.toByteArray()
    }

    private fun extractControlFile(tar: ByteArray): String {
        var offset = 0
        while (offset + 512 <= tar.size) {
            val header = tar.copyOfRange(offset, offset + 512)
            if (header.all { it == 0.toByte() }) break
            val name = String(header, 0, 100, Charsets.UTF_8).trimEnd('\u0000')
            val prefix = String(header, 345, 155, Charsets.UTF_8).trimEnd('\u0000')
            val fullName = if (prefix.isBlank()) name else "$prefix/$name"
            val sizeString = String(header, 124, 12, Charsets.US_ASCII).trim('\u0000', ' ')
            val size = sizeString.toLongOrNull(8) ?: 0L
            require(size >= 0 && size <= MAX_CONTROL_ARCHIVE) { "Некорректный размер файла в control.tar." }
            val dataStart = offset + 512
            val dataEnd = dataStart + size.toInt()
            require(dataEnd <= tar.size) { "Обрезанный control.tar." }
            if (fullName == "control" || fullName.endsWith("/control")) {
                return String(tar, dataStart, size.toInt(), Charsets.UTF_8)
            }
            offset = dataStart + (((size + 511) / 512) * 512).toInt()
        }
        error("В control.tar не найден файл control.")
    }

    private fun parseDeb822(text: String): Map<String, String> {
        val fields = linkedMapOf<String, String>()
        var current: String? = null
        text.lineSequence().forEach { line ->
            if ((line.startsWith(" ") || line.startsWith("\t")) && current != null) {
                fields[current!!] = fields[current!!] + "\n" + line.trim()
            } else {
                val colon = line.indexOf(':')
                if (colon > 0) {
                    current = line.substring(0, colon)
                    fields[current!!] = line.substring(colon + 1).trim()
                }
            }
        }
        return fields
    }

    private fun readMaybeExact(input: InputStream, count: Int): ByteArray? {
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(out, offset, count - offset)
            if (n < 0) return if (offset == 0) null else error("Обрезанный архив DEB.")
            offset += n
        }
        return out
    }

    private fun readExact(input: InputStream, count: Int): ByteArray =
        readMaybeExact(input, count) ?: error("Обрезанный архив DEB.")

    private fun skipExact(input: InputStream, count: Long) {
        var remaining = count
        val buffer = ByteArray(8192)
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped > 0) {
                remaining -= skipped
            } else {
                val read = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (read < 0) error("Обрезанный архив DEB.")
                remaining -= read
            }
        }
    }
}

