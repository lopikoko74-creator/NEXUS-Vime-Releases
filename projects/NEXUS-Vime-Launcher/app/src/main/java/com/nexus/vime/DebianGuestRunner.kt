package com.nexus.vime

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit

object DebianGuestRunner {
    data class Result(val ok: Boolean, val report: String)

    fun smokeTest(context: Context): Result = runCatching {
        require(DebianRootfsProvisioner.installed(context)) { "Debian ещё не установлен." }
        val root = DebianRootfsProvisioner.rootfs(context)
        val native = File(context.applicationInfo.nativeLibraryDir)
        val proot = File(native, "libproot.so")
        val loader = File(native, "libproot_loader.so")
        val loader32 = File(native, "libproot_loader32.so")
        check(proot.canExecute() && loader.canExecute() && loader32.canExecute()) { "Не найдены исполняемые файлы PRoot." }
        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "/bin/sh", "-c",
            "echo NEXUS_DEBIAN_GUEST_OK; uname -m; getconf GNU_LIBC_VERSION; cat /etc/os-release | head -n 4; test -x /usr/bin/dpkg && echo DPKG_PRESENT"
        )
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()
        val output = StringBuilder()
        val reader = Thread {
            process.inputStream.bufferedReader().useLines { lines -> lines.forEach { output.append(it).append('\n') } }
        }
        reader.start()
        if (!process.waitFor(45, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1000)
            return Result(false, "Тайм-аут запуска Debian guest (45 секунд).\n" + output)
        }
        reader.join(2000)
        val text = output.toString()
        val glibcOk = text.lineSequence().any(::isGlibcVersionLine)
        val archOk = Regex("(?m)^\\s*aarch64\\s*$").containsMatchIn(text)
        val debianOk = Regex("(?im)^\\s*ID=debian\\s*$|^\\s*PRETTY_NAME=.?Debian").containsMatchIn(text)
        val dpkgOk = text.contains("DPKG_PRESENT")
        val commandOk = process.exitValue() == 0 && text.contains("NEXUS_DEBIAN_GUEST_OK")
        val report = buildString {
            appendLine("PRoot exit code: " + process.exitValue())
            append(text)
            appendLine()
            appendLine("Проверка ARM64 (aarch64): " + if (archOk) "OK" else "НЕ ПРОЙДЕНА")
            appendLine("Проверка glibc: " + if (glibcOk) "OK" else "НЕ ПРОЙДЕНА")
            appendLine("Проверка Debian: " + if (debianOk) "OK" else "НЕ ПРОЙДЕНА")
            appendLine("Проверка dpkg: " + if (dpkgOk) "OK" else "НЕ ПРОЙДЕНА")
            append("Результат: ")
            append(if (commandOk && archOk && glibcOk && debianOk && dpkgOk)
                "Debian ARM64 / glibc выполняет Linux-команды."
            else "Debian rootfs найден, но одна или несколько проверок гостевой среды не пройдены.")
        }
        Result(commandOk && archOk && glibcOk && debianOk && dpkgOk, report)
    }.getOrElse { Result(false, "Ошибка Debian guest: " + (it.message ?: it.javaClass.simpleName)) }

    internal fun isGlibcVersionLine(line: String): Boolean =
        Regex("^(?:glibc|GNU libc)\\s+\\d+(?:\\.\\d+)+$", RegexOption.IGNORE_CASE)
            .matches(line.trim())
}

