package com.nexus.vime

import android.content.Context
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Installs an amd64 Debian package payload into the app-private Debian guest.
 * Extraction is content-addressed and staged so repeated Play presses do not
 * delete/re-extract a healthy client. Package scripts and dependencies are
 * deliberately handled by later provisioning stages.
 */
object DebGuestInstaller {
    data class Result(val ok: Boolean, val report: String)

    private const val INSTALL_MARKER = ".nexus-source.sha256"

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun extractAndAudit(context: Context, debFile: File, progress: (String) -> Unit = {}): Result =
        runCatching {
            require(debFile.isFile && debFile.length() > 0L) {
                "Сохранённый DEB не найден или пуст."
            }
            require(DebianRootfsProvisioner.installed(context)) {
                "Сначала установи Debian ARM64."
            }

            val sourceHash = sha256(debFile)
            val root = DebianRootfsProvisioner.rootfs(context)
            val target = File(root, "opt/nexus/vimeworld")
            val marker = File(target, INSTALL_MARKER)
            val alreadyInstalled = marker.isFile &&
                runCatching { marker.readText().trim() == sourceHash }.getOrDefault(false) &&
                target.walkTopDown().any { it.isFile && it.name != INSTALL_MARKER && it.canRead() }

            if (alreadyInstalled) {
                return@runCatching Result(
                    true,
                    buildString {
                        appendLine("DEB: ${debFile.name}")
                        appendLine("SHA-256: $sourceHash")
                        appendLine("Пакет распакован: УЖЕ УСТАНОВЛЕН")
                        appendLine("Повторная распаковка: ПРОПУЩЕНА")
                        appendLine("Каталог гостя: /opt/nexus/vimeworld")
                        appendLine("Исполняемые файлы: обнаружены")
                        appendLine()
                        appendLine("NEXUS_VIME_DEB_ALREADY_INSTALLED")
                        appendLine("Payload сохранён и соответствует текущему DEB.")
                    }
                )
            }

            val native = File(context.applicationInfo.nativeLibraryDir)
            val proot = File(native, "libproot.so")
            val loader = File(native, "libproot_loader.so")
            val loader32 = File(native, "libproot_loader32.so")
            check(proot.canExecute() && loader.canExecute() && loader32.canExecute()) {
                "Не найдены исполняемые компоненты PRoot."
            }

            val guestTmp = File(root, "tmp")
            check(guestTmp.mkdirs() || guestTmp.isDirectory) {
                "Не удалось создать временный каталог Debian /tmp."
            }
            val guestVarTmp = File(root, "var/tmp")
            check(guestVarTmp.mkdirs() || guestVarTmp.isDirectory) {
                "Не удалось создать временный каталог Debian /var/tmp."
            }
            val guestDebMount = File(guestTmp, "nexus-vimeworld.deb")
            if (!guestDebMount.exists()) {
                check(guestDebMount.createNewFile()) {
                    "Не удалось подготовить точку монтирования DEB в /tmp."
                }
            }

            val script = """
                set -eu
                mkdir -p /tmp /var/tmp /opt/nexus
                chmod 1777 /tmp /var/tmp
                export TMPDIR=/tmp
                test -d /tmp && test -w /tmp
                echo NEXUS_VIME_TEMP_DIR_READY
                echo NEXUS_VIME_DEB_AUDIT_BEGIN
                test -x /usr/bin/dpkg-deb
                echo "PACKAGE CONTROL:"
                dpkg-deb -f /tmp/nexus-vimeworld.deb Package Version Architecture Depends
                ARCH="$(dpkg-deb -f /tmp/nexus-vimeworld.deb Architecture)"
                if [ "${'$'}ARCH" != "amd64" ]; then
                    echo "NEXUS_VIME_UNSUPPORTED_ARCH:${'$'}ARCH"
                    exit 31
                fi

                STAGING=/opt/nexus/vimeworld.staging
                BACKUP=/opt/nexus/vimeworld.previous
                rm -rf "${'$'}STAGING"
                mkdir -p "${'$'}STAGING"
                echo "EXTRACTING PACKAGE PAYLOAD INTO STAGING..."
                dpkg-deb -x /tmp/nexus-vimeworld.deb "${'$'}STAGING"
                test -n "$(find "${'$'}STAGING" -type f -print -quit)"
                if ! find "${'$'}STAGING" -type f -perm /111 -print -quit | grep -q .; then
                    echo "NEXUS_VIME_NO_EXECUTABLE_PAYLOAD"
                    exit 32
                fi
                echo "$sourceHash" > "${'$'}STAGING/$INSTALL_MARKER"

                echo "EXECUTABLE FILE CANDIDATES:"
                find "${'$'}STAGING" -type f -perm /111 -print | head -n 80 || true
                echo "ELF / INTERPRETER SCAN:"
                find "${'$'}STAGING" -type f -perm /111 -print | while IFS= read -r candidate; do
                    file "${'$'}candidate" 2>/dev/null || true
                    readelf -h "${'$'}candidate" 2>/dev/null | grep -E 'Class:|Machine:' || true
                    readelf -l "${'$'}candidate" 2>/dev/null | grep -E 'interpreter|Requesting program interpreter' || true
                done

                rm -rf "${'$'}BACKUP"
                if [ -e /opt/nexus/vimeworld ]; then mv /opt/nexus/vimeworld "${'$'}BACKUP"; fi
                if mv "${'$'}STAGING" /opt/nexus/vimeworld; then
                    rm -rf "${'$'}BACKUP"
                else
                    if [ -e "${'$'}BACKUP" ] && [ ! -e /opt/nexus/vimeworld ]; then
                        mv "${'$'}BACKUP" /opt/nexus/vimeworld
                    fi
                    exit 33
                fi
                test -s /opt/nexus/vimeworld/$INSTALL_MARKER
                echo NEXUS_VIME_DEB_EXTRACTED
                echo "PAYLOAD SIZE:"
                du -sh /opt/nexus/vimeworld
            """.trimIndent()

            progress("Подготовка DEB в Debian...")
            val command = listOf(
                proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
                "-b", "/dev", "-b", "/proc", "-b", "/sys",
                "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
                "/bin/sh", "-lc", script
            )
            val process = ProcessBuilder(command).redirectErrorStream(true).apply {
                environment()["PROOT_LOADER"] = loader.absolutePath
                environment()["PROOT_LOADER_32"] = loader32.absolutePath
                environment()["PROOT_TMP_DIR"] =
                    File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
                environment()["HOME"] = "/root"
                environment()["PATH"] =
                    "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
                environment()["LANG"] = "C.UTF-8"
            }.start()

            val output = StringBuilder()
            val reader = Thread {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 40_000) {
                                output.delete(0, output.length - 30_000)
                            }
                        }
                        progress(line.take(180))
                    }
                }
            }.apply { isDaemon = true; start() }

            if (!process.waitFor(5, TimeUnit.MINUTES)) {
                process.destroyForcibly()
                reader.join(1500)
                error("Распаковка DEB превысила лимит 5 минут. Вывод:\\n$output")
            }
            reader.join(2000)
            val log = synchronized(output) { output.toString() }
            val success = process.exitValue() == 0 &&
                log.contains("NEXUS_VIME_DEB_EXTRACTED") &&
                marker.isFile && marker.readText().trim() == sourceHash
            Result(success, buildString {
                appendLine("DEB: ${debFile.name}")
                appendLine("Размер: ${debFile.length()} bytes")
                appendLine("SHA-256: $sourceHash")
                appendLine("PRoot exit code: ${process.exitValue()}")
                appendLine("Пакет распакован: ${if (success) "ДА" else "НЕТ"}")
                appendLine("Каталог гостя: /opt/nexus/vimeworld")
                appendLine()
                append(log)
                if (success) {
                    appendLine(
                        "\nВАЖНО: payload распакован. Зависимости не установлены, бинарник не запускался."
                    )
                }
            })
        }.getOrElse {
            Result(false, "Ошибка распаковки DEB: ${it.message ?: it.javaClass.simpleName}")
        }
}

