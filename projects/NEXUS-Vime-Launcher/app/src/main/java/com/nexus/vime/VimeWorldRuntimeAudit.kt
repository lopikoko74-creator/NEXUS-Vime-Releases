package com.nexus.vime

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit

/** Inspects the installed VimeWorld payload without executing its binaries. */
object VimeWorldRuntimeAudit {
    data class Result(val ok: Boolean, val report: String)

    fun run(context: Context, debFile: File): Result = runCatching {
        require(debFile.isFile && debFile.length() > 0L) { "Исходный VimeWorld DEB не найден." }
        require(DebianRootfsProvisioner.installed(context)) { "Debian ARM64 ещё не установлен." }

        val root = DebianRootfsProvisioner.rootfs(context)
        require(File(root, "opt/nexus/vimeworld").isDirectory) {
            "Каталог /opt/nexus/vimeworld не найден."
        }

        val native = File(context.applicationInfo.nativeLibraryDir)
        val proot = File(native, "libproot.so")
        val loader = File(native, "libproot_loader.so")
        val loader32 = File(native, "libproot_loader32.so")
        check(proot.canExecute() && loader.canExecute() && loader32.canExecute()) {
            "Не найдены компоненты PRoot."
        }

        // Keep this shell script free of Kotlin-interpolated dollar variables.
        val script = """
            set +e
            # Minimal Debian rootfs archives may omit the volatile /tmp directory.
            # Create it before dpkg-deb attempts to allocate its own temporary files.
            mkdir -p /tmp /var/tmp
            chmod 1777 /tmp /var/tmp 2>/dev/null || true
            export TMPDIR=/tmp
            export HOME=/root
            # Verify dpkg-deb can actually allocate its temporary workspace.
            # Confirm that the guest can allocate a temporary directory.
            if ! mktemp -d /tmp/nexus-audit.XXXXXX >/dev/null 2>&1; then
                echo NEXUS_AUDIT_TMP_FAILED
                exit 1
            fi
            echo NEXUS_AUDIT_TMP_OK
            echo NEXUS_VIME_RUNTIME_AUDIT_BEGIN
            echo "=== TEMP DIRECTORY ==="
            ls -ld /tmp /var/tmp 2>&1
            echo "=== PACKAGE METADATA ==="
            dpkg-deb -f /tmp/nexus-vimeworld.deb Package Version Architecture Depends 2>&1
            echo "=== PAYLOAD SIZE ==="
            du -sh /opt/nexus/vimeworld 2>&1
            echo "=== DESKTOP ENTRY POINTS ==="
            find /opt/nexus/vimeworld -type f -name '*.desktop' -print 2>/dev/null
            find /opt/nexus/vimeworld -type f -name '*.desktop' -exec grep -H -E '^(Name|Exec|TryExec|Path|Icon|Terminal)=' {} \; 2>/dev/null
            echo "=== EXECUTABLE CANDIDATES ==="
            find /opt/nexus/vimeworld -type f -perm /111 -print 2>/dev/null | head -n 100
            find /opt/nexus/vimeworld -type f -perm /111 -exec file {} \; 2>/dev/null | head -n 160
            find /opt/nexus/vimeworld -type f -perm /111 -exec readelf -h {} \; 2>/dev/null | grep -E 'Class:|Machine:' | head -n 160
            find /opt/nexus/vimeworld -type f -perm /111 -exec readelf -l {} \; 2>/dev/null | grep -E 'interpreter|Requesting program interpreter' | head -n 100
            find /opt/nexus/vimeworld -type f -perm /111 -exec readelf -d {} \; 2>/dev/null | grep NEEDED | head -n 200
            echo "=== JAVA ARCHIVES ==="
            find /opt/nexus/vimeworld -type f -name '*.jar' -print 2>/dev/null | head -n 100
            find /opt/nexus/vimeworld -type f -name '*.jar' -exec unzip -p {} META-INF/MANIFEST.MF \; 2>/dev/null | grep -E '^(Main-Class|Class-Path|Implementation-Version):' | head -n 100
            echo "=== LAUNCHER SCRIPT CANDIDATES ==="
            find /opt/nexus/vimeworld -type f \( -name '*.sh' -o -name '*launch*' -o -name '*vime*' \) -print 2>/dev/null | head -n 100
            echo "=== OFFICIAL LAUNCHER WRAPPER ==="
            if test -f /opt/nexus/vimeworld/usr/bin/vimeworld; then
                sed -n '1,240p' /opt/nexus/vimeworld/usr/bin/vimeworld
            else
                echo "No /usr/bin/vimeworld wrapper in payload"
            fi
            echo "=== LIBRARY / RUNTIME LOCATIONS ==="
            find /opt/nexus/vimeworld/usr/lib -maxdepth 3 -type f \( -name '*.so*' -o -name '*.pak' -o -name '*.dat' \) -print 2>/dev/null | head -n 160
            echo "=== REQUIRED AUDIT TOOLS ==="
            command -v dpkg-deb
            command -v file
            command -v readelf
            command -v find
            command -v grep
            command -v unzip
            command -v sed
            echo NEXUS_VIME_RUNTIME_AUDIT_END
            exit 0
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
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
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    synchronized(output) {
                        output.appendLine(line)
                        if (output.length > 58_000) output.delete(0, output.length - 48_000)
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        if (!process.waitFor(90, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            return Result(false, "Аудит клиента превысил лимит 90 секунд.\n" +
                synchronized(output) { output.toString() })
        }
        reader.join(2000)
        val log = synchronized(output) { output.toString() }
        val completed = process.exitValue() == 0 &&
            log.contains("NEXUS_VIME_RUNTIME_AUDIT_BEGIN") &&
            log.contains("NEXUS_VIME_RUNTIME_AUDIT_END")
        Result(completed, buildString {
            appendLine("Каталог клиента: /opt/nexus/vimeworld")
            appendLine("PRoot exit code: ${process.exitValue()}")
            appendLine("Аудит завершён: ${if (completed) "ДА" else "НЕТ"}")
            appendLine()
            append(log)
            appendLine()
            appendLine("ВАЖНО: этот этап только анализирует файлы. Исполняемые файлы VimeWorld не запускались.")
        })
    }.getOrElse { Result(false, "Ошибка аудита VimeWorld: ${it.message ?: it.javaClass.simpleName}") }
}

