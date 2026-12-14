package com.nexus.vime

import android.content.Context
import android.os.Build
import java.io.DataInputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.TimeUnit

object RuntimeSmokeTest {
    data class Result(val success: Boolean, val report: String)

    private data class ElfInfo(val elfClass: Int, val machine: Int) {
        fun describe(): String {
            val bits = if (elfClass == 2) "ELF64" else if (elfClass == 1) "ELF32" else "unknown ELF class"
            val cpu = when (machine) {
                183 -> "AArch64"
                40 -> "ARM"
                else -> "machine=$machine"
            }
            return "$bits / $cpu"
        }
    }

    fun run(context: Context): Result = runCatching {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val proot = File(nativeDir, "libproot.so")
        val loader = File(nativeDir, "libproot_loader.so")
        val loader32 = File(nativeDir, "libproot_loader32.so")
        val tmp = File(context.cacheDir, "proot-tmp").apply { mkdirs() }

        check(proot.isFile && proot.canExecute()) { "PRoot не найден или не исполняемый: ${proot.absolutePath}" }
        check(loader.isFile && loader.canExecute()) { "PRoot loader не найден или не исполняемый: ${loader.absolutePath}" }
        check(loader32.isFile && loader32.canExecute()) { "PRoot loader32 не найден или не исполняемый: ${loader32.absolutePath}" }
        check(tmp.isDirectory && tmp.canWrite()) { "Не удалось создать временную папку PRoot: ${tmp.absolutePath}" }

        val prootElf = readElf(proot)
        val loaderElf = readElf(loader)
        val loader32Elf = readElf(loader32)
        check(prootElf.elfClass == 2 && prootElf.machine == 183) {
            "Неверная архитектура PRoot: ${prootElf.describe()}, ожидалась ELF64/AArch64."
        }
        check(loaderElf.elfClass == 2 && loaderElf.machine == 183) {
            "Неверная архитектура loader: ${loaderElf.describe()}, ожидалась ELF64/AArch64."
        }
        check(loader32Elf.elfClass == 1 && loader32Elf.machine == 40) {
            "Неверная архитектура loader32: ${loader32Elf.describe()}, ожидалась ELF32/ARM."
        }

        val env = mapOf(
            "PROOT_LOADER" to loader.absolutePath,
            "PROOT_LOADER_32" to loader32.absolutePath,
            "PROOT_TMP_DIR" to tmp.absolutePath
        )
        val version = execute(listOf(proot.absolutePath, "--version"), env, 8)
        val versionText = version.second.trim()
        if (version.first != 0) {
            return@runCatching Result(false, buildString {
                appendLine(deviceInfo())
                appendLine("PRoot: ${prootElf.describe()} | ${proot.length()} bytes")
                appendLine("Loader: ${loaderElf.describe()} | ${loader.length()} bytes")
                appendLine("Loader32: ${loader32Elf.describe()} | ${loader32.length()} bytes")
                appendLine("Каталог nativeLibraryDir: ${nativeDir.absolutePath}")
                appendLine("PRoot --version завершился с кодом ${version.first}")
                append(versionText.ifBlank { "(нет вывода)" })
            })
        }

        val processVm = Regex("process_vm\\s*=\\s*(yes|no)").find(versionText)?.groupValues?.get(1) ?: "неизвестно"
        val seccomp = Regex("seccomp_filter\\s*=\\s*(yes|no)").find(versionText)?.groupValues?.get(1) ?: "неизвестно"
        val child = execute(listOf(proot.absolutePath, "-r", "/", "-w", "/", "/system/bin/id"), env, 12)

        val report = buildString {
            appendLine(deviceInfo())
            appendLine("PRoot: ${prootElf.describe()} | ${proot.length()} bytes")
            appendLine("Loader: ${loaderElf.describe()} | ${loader.length()} bytes")
            appendLine("Loader32: ${loader32Elf.describe()} | ${loader32.length()} bytes")
            appendLine("Каталог nativeLibraryDir: ${nativeDir.absolutePath}")
            appendLine()
            appendLine("PRoot capabilities: process_vm_readv = $processVm, seccomp_filter = $seccomp")
            appendLine("PRoot version:")
            appendLine(versionText)
            appendLine()
            appendLine("Проверка дочернего процесса через PRoot (Android /system/bin/id):")
            appendLine("Код завершения: ${child.first}")
            appendLine(child.second.trim().ifBlank { "(нет вывода)" })
            appendLine()
            append(
                when {
                    processVm == "no" ->
                        "РЕЗУЛЬТАТ: эта сборка PRoot не использует process_vm_readv. Для современных Android нужна пересборка с Android API 23+. Проверка дочернего процесса не считается достоверной."
                    child.first == 0 ->
                        "РЕЗУЛЬТАТ: PRoot запустился и смог выполнить дочернюю команду Android. Это ещё не подтверждает запуск Debian/glibc или VimeWorld."
                    child.first == -1 ->
                        "РЕЗУЛЬТАТ: PRoot запустился, но дочерняя команда превысила лимит времени. Linux runtime не подтверждён."
                    else ->
                        "РЕЗУЛЬТАТ: PRoot запускается, но дочерняя команда не прошла. Нужен анализ ошибок на устройстве; Debian runtime не подтверждён."
                }
            )
        }
        Result(processVm != "no" && child.first == 0, report)
    }.getOrElse {
        Result(false, "Ошибка PRoot smoke test: ${it.javaClass.simpleName}: ${it.message ?: "без описания"}")
    }

    private fun deviceInfo(): String =
        "Устройство: ${Build.MANUFACTURER} ${Build.MODEL} | Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})"

    private fun readElf(file: File): ElfInfo {
        val header = ByteArray(20)
        DataInputStream(FileInputStream(file)).use { it.readFully(header) }
        check(header[0] == 0x7f.toByte() && header[1] == 'E'.code.toByte() &&
            header[2] == 'L'.code.toByte() && header[3] == 'F'.code.toByte()) {
            "Файл не является ELF: ${file.name}"
        }
        val elfClass = header[4].toInt() and 0xff
        val dataEncoding = header[5].toInt() and 0xff
        check(dataEncoding == 1) { "Неподдерживаемый порядок байтов ELF: ${file.name}" }
        val machine = ((header[19].toInt() and 0xff) shl 8) or (header[18].toInt() and 0xff)
        return ElfInfo(elfClass, machine)
    }

    private fun execute(command: List<String>, environment: Map<String, String>, timeoutSeconds: Long): Pair<Int, String> {
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .apply { environment().putAll(environment) }
            .start()
        val output = StringBuilder()
        val reader = Thread {
            process.inputStream.bufferedReader().useLines { lines -> lines.forEach { output.appendLine(it) } }
        }
        reader.start()
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1000)
            return -1 to "Тайм-аут после $timeoutSeconds секунд."
        }
        reader.join(1000)
        return process.exitValue() to output.toString()
    }
}

