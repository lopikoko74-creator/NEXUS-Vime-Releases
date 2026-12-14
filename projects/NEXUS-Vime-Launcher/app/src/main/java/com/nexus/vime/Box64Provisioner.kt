package com.nexus.vime

import android.content.Context
import android.os.StatFs
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

object Box64Provisioner {
    private const val BOX64_COMMIT = "b8e162ba638a5ba80ef162e5b030cc04f87a3e18"
    private const val MIN_FREE_BYTES = 3L * 1024L * 1024L * 1024L
    private const val TIMEOUT_MINUTES = 45L

    data class Result(val ok: Boolean, val report: String)

    fun installAndTest(context: Context, progress: (String) -> Unit = {}): Result = runCatching {
        require(DebianRootfsProvisioner.installed(context)) {
            "Сначала установи Debian ARM64 и проверь его кнопкой «ТЕСТ DEBIAN / GLIBC»."
        }
        val root = DebianRootfsProvisioner.rootfs(context)
        val box64Installed = File(root, "usr/local/bin/box64").canExecute()
        val assemblerInstalled = File(root, "usr/bin/x86_64-linux-gnu-as").canExecute()
        val linkerInstalled = File(root, "usr/bin/x86_64-linux-gnu-ld").canExecute()
        if (!box64Installed || !assemblerInstalled || !linkerInstalled) {
            val free = StatFs(context.filesDir.absolutePath).availableBytes
            require(free >= MIN_FREE_BYTES) {
                "Для первой сборки Box64 нужно минимум 3 ГБ свободного места. Сейчас доступно ${free / 1048576} МБ."
            }
        }
        val native = File(context.applicationInfo.nativeLibraryDir)
        val proot = File(native, "libproot.so")
        val loader = File(native, "libproot_loader.so")
        val loader32 = File(native, "libproot_loader32.so")
        check(proot.canExecute() && loader.canExecute() && loader32.canExecute()) { "Не найдены исполняемые файлы PRoot." }

        val smokeSource = File(root, "tmp/nexus-box64-smoke.S")
        check(smokeSource.parentFile?.isDirectory == true) { "В Debian rootfs отсутствует /tmp." }
        context.assets.open("box64-smoke.S").use { input ->
            FileOutputStream(smokeSource).use { output -> input.copyTo(output) }
        }

        val script = """
            set -eu
            # Reuse an existing working Box64 build on every Play press.
            if [ -x /usr/local/bin/box64 ] && command -v x86_64-linux-gnu-as >/dev/null 2>&1 && command -v x86_64-linux-gnu-ld >/dev/null 2>&1; then
                echo NEXUS_BOX64_EXISTING_CHECK
                x86_64-linux-gnu-as /tmp/nexus-box64-smoke.S -o /tmp/nexus-box64-smoke.o
                x86_64-linux-gnu-ld -static -o /tmp/nexus-box64-smoke /tmp/nexus-box64-smoke.o
                /usr/local/bin/box64 --version
                /usr/local/bin/box64 /tmp/nexus-box64-smoke
                echo NEXUS_BOX64_X86_64_OK
                echo NEXUS_BOX64_X86_64_TEST_PASSED
                exit 0
            fi
            export DEBIAN_FRONTEND=noninteractive
            export LANG=C.UTF-8
            BOX64_COMMIT=b8e162ba638a5ba80ef162e5b030cc04f87a3e18
            echo NEXUS_BOX64_SETUP_BEGIN
            echo NEXUS_PROOT_LINK2SYMLINK_ENABLED
            # Android networks often have broken IPv6 routing inside PRoot.
            # Force IPv4 and retry transient mirror failures instead of letting
            # apt misreport an unreachable security mirror as a missing Release file.
            apt-get -o Acquire::ForceIPv4=true -o Acquire::Retries=4 \
                -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 update
            # Repair an interrupted package transaction before asking apt to install
            # anything. Previously we only ran "dpkg --audit" and ignored its result,
            # so the interrupted state was guaranteed to block the next apt install.
            echo NEXUS_DPKG_RECOVERY_BEGIN
            echo "dpkg version: $(dpkg --version | head -n 1)"
            echo "identity: $(id)"
            echo "dpkg admin directory:"
            ls -ld /var/lib/dpkg
            ls -l /var/lib/dpkg/status /var/lib/dpkg/status-old 2>&1 || true
            echo "pending update records:"
            ls -la /var/lib/dpkg/updates 2>&1 || true
            echo "dpkg audit before recovery:"
            dpkg --audit || true

            # Probe ordinary writes and hard links separately. This identifies the
            # PRoot/filesystem failure mode without modifying the package database.
            if touch /var/lib/dpkg/.nexus-write-probe 2>/dev/null; then
                echo NEXUS_DPKG_WRITE_PROBE_OK
                rm -f /var/lib/dpkg/.nexus-write-probe
            else
                echo NEXUS_DPKG_WRITE_PROBE_FAILED
            fi
            echo NEXUS_PROOT_LINKAT_PARENT_PATCH_ENABLED
            if touch /var/lib/dpkg/.nexus-link-probe 2>/dev/null; then
                if ln /var/lib/dpkg/.nexus-link-probe /var/lib/dpkg/.nexus-link-probe2 2>/tmp/nexus-link-probe.err; then
                    echo NEXUS_DPKG_HARDLINK_PROBE_OK
                    rm -f /var/lib/dpkg/.nexus-link-probe2
                else
                    echo NEXUS_DPKG_HARDLINK_PROBE_FAILED
                    cat /tmp/nexus-link-probe.err 2>/dev/null || true
                    rm -f /var/lib/dpkg/.nexus-link-probe
                    exit 41
                fi
                rm -f /var/lib/dpkg/.nexus-link-probe
                rm -f /tmp/nexus-link-probe.err
            else
                echo NEXUS_DPKG_PROBE_SETUP_FAILED
                exit 41
            fi

            # --force-unsafe-io disables dpkg's fsync-heavy path, which is useful
            # on Android's PRoot-backed filesystem. It does not discard package
            # state or force-overwrite files.
            if ! dpkg --configure -a --force-unsafe-io; then
                echo NEXUS_DPKG_RECOVERY_FAILED
                echo "dpkg audit after failed recovery:"
                dpkg --audit || true
                echo "status metadata:"
                stat /var/lib/dpkg /var/lib/dpkg/status /var/lib/dpkg/status-old 2>&1 || true
                echo "update metadata:"
                ls -la /var/lib/dpkg/updates 2>&1 || true
                exit 42
            fi
            AUDIT="$(dpkg --audit 2>&1 || true)"
            if [ -n "${'$'}AUDIT" ]; then
                echo NEXUS_DPKG_AUDIT_NOT_CLEAN
                echo "${'$'}AUDIT"
                exit 43
            fi
            echo NEXUS_DPKG_RECOVERY_OK

            # Keep the Debian base stable: install only the tools needed to build
            # Box64, without upgrading libc, dpkg, or other core system packages.
            apt-get -o Dpkg::Options::=--force-unsafe-io install -y --no-upgrade --no-install-recommends \
                ca-certificates git cmake build-essential binutils-x86-64-linux-gnu file python3 pkg-config
            SRC=/opt/nexus/box64-src
            rm -rf "${'$' }SRC"
            mkdir -p /opt/nexus
            git -C /opt/nexus init box64-src
            git -C "${'$' }SRC" remote add origin https://github.com/ptitSeb/box64.git
            git -C "${'$' }SRC" fetch --depth 1 origin ${'$' }BOX64_COMMIT
            git -C "${'$' }SRC" checkout --detach FETCH_HEAD
            test "$(git -C "${'$' }SRC" rev-parse HEAD)" = "${'$' }BOX64_COMMIT"
            echo NEXUS_BOX64_SOURCE_PINNED
            cmake -S "${'$' }SRC" -B "${'$' }SRC/build" -DARM64=1 -DARM_DYNAREC=ON -DBAD_SIGNAL=ON -DCMAKE_BUILD_TYPE=Release
            cmake --build "${'$' }SRC/build" --parallel 2
            cmake --install "${'$' }SRC/build" --prefix /usr/local
            test -x /usr/local/bin/box64
            echo NEXUS_BOX64_INSTALLED
            echo NEXUS_BOX64_X86_64_OK
            x86_64-linux-gnu-as /tmp/nexus-box64-smoke.S -o /tmp/nexus-box64-smoke.o
            x86_64-linux-gnu-ld -static -o /tmp/nexus-box64-smoke /tmp/nexus-box64-smoke.o
            file /tmp/nexus-box64-smoke
            /usr/local/bin/box64 --version
            /usr/local/bin/box64 /tmp/nexus-box64-smoke
            echo NEXUS_BOX64_X86_64_TEST_PASSED
            rm -rf "${'$' }SRC"
            rm -f /tmp/nexus-box64-smoke.S /tmp/nexus-box64-smoke.o /tmp/nexus-box64-smoke
        """.trimIndent()

        progress("Подготовка Debian для сборки Box64. Это займёт время...")
        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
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
            process.inputStream.bufferedReader().useLines { stream ->
                stream.forEach { line ->
                    synchronized(output) {
                        output.appendLine(line)
                        if (output.length > 48_000) output.delete(0, output.length - 32_000)
                    }
                    progress(line.take(180))
                }
            }
        }.apply { isDaemon = true; start() }

        val finished = process.waitFor(TIMEOUT_MINUTES, TimeUnit.MINUTES)
        if (!finished) {
            process.destroyForcibly()
            reader.join(2_000)
            error("Сборка Box64 превысила лимит 45 минут и была остановлена. Последний вывод:\n$output")
        }
        reader.join(3_000)
        val report = synchronized(output) { output.toString() }
        val exitCode = process.exitValue()
        val ok = exitCode == 0 &&
            report.contains("NEXUS_BOX64_X86_64_OK") &&
            report.contains("NEXUS_BOX64_X86_64_TEST_PASSED")
        Result(
            ok,
            buildString {
                appendLine("Box64 source commit: $BOX64_COMMIT")
                appendLine("PRoot hardlink emulation: --link2symlink enabled")
                appendLine("PRoot exit code: $exitCode")
                appendLine("ARM64 dynarec: requested")
                appendLine("Android mixed-kernel BAD_SIGNAL: enabled")
                appendLine("x86_64 static ELF smoke test: ${if (ok) "PASSED" else "FAILED"}")
                appendLine()
                append(report)
                if (!ok) appendLine("\nBox64 не прошёл все проверки. Отправь этот отчёт для разбора.")
            }
        )
    }.getOrElse {
        Result(false, "Ошибка установки Box64: ${it.message ?: it.javaClass.simpleName}")
    }
}

