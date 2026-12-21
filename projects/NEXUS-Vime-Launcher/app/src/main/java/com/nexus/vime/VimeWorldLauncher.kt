package com.nexus.vime

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Installs the selected official VimeWorld Debian package and starts its
 * x86_64 launcher inside the app-private Debian guest through Box64.
 */
object VimeWorldLauncher {
    data class Result(val started: Boolean, val report: String)

    @Volatile private var gameProcess: Process? = null
    @Volatile private var lastOutput: String = ""

    /**
     * Keeps only the diagnostic sections that explain why the GUI did not
     * create a usable X11 window. Avoid attaching hundreds of package/runtime
     * lines to the Android error dialog.
     */
    private fun diagnosticSummary(raw: String): String {
        if (raw.isBlank()) return "Диагностический журнал пуст."
        val lines = raw.lineSequence().toList()
        val sections = listOf(
            Triple("NEXUS_VIME_X11_WINDOW_TREE_BEGIN", "NEXUS_VIME_X11_WINDOW_TREE_END", 10),
            Triple("NEXUS_VIME_X11_ROOT_PROPERTIES_BEGIN", "NEXUS_VIME_X11_ROOT_PROPERTIES_END", 6),
            Triple("NEXUS_VIME_X11_SOCKET_CHECK_BEGIN", "NEXUS_VIME_X11_SOCKET_CHECK_END", 6),
            Triple("NEXUS_VIME_PROCESS_TREE_BEGIN", "NEXUS_VIME_PROCESS_TREE_END", 26),
            Triple("NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN", "NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END", 8),
            Triple("NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN", "NEXUS_VIME_MAIN_PROCESS_STATUS_END", 8),
            Triple("NEXUS_VIME_WEBKIT_LOGS_BEGIN", "NEXUS_VIME_WEBKIT_LOGS_END", 12),
            Triple("NEXUS_VIME_BOX64_LOG_BEGIN", "NEXUS_VIME_BOX64_LOG_END", 18)
        )
        val selected = mutableListOf<String>()
        for ((startMarker, endMarker, limit) in sections) {
            val start = lines.indexOfLast { it.contains(startMarker) }
            if (start < 0) continue
            val end = (start + 1 until lines.size).firstOrNull { lines[it].contains(endMarker) } ?: continue
            selected += lines.subList(start, end + 1).takeLast(limit + 2)
        }
        lines.filter {
            it.contains("NEXUS_VIME_WINDOW_MISSING") ||
                it.contains("NEXUS_VIME_WINDOW_READY") ||
                it.contains("NEXUS_VIME_ENTRY=") ||
                it.contains("NEXUS_VIME_GTK_MODE=")
        }.takeLast(6).forEach { selected += it }
        val result = selected.distinct().joinToString("\n").takeLast(6_500)
        return if (result.isNotBlank()) result
        else ShortLog.compact(raw, 28, 3_600)
    }

    fun start(context: Context, debFile: File, progress: (String) -> Unit = {}): Result = runCatching {
        require(DebianRootfsProvisioner.installed(context)) { "Debian ARM64 ещё не установлен." }
        require(debFile.isFile && debFile.length() > 0L) { "Оригинальный VimeWorld DEB не найден." }
        check(LinuxDisplayProvisioner.isReady()) { "Linux-дисплей не запущен." }
        check(gameProcess?.isAlive != true) { "Процесс VimeWorld уже работает." }

        val root = DebianRootfsProvisioner.rootfs(context)
        check(File(root, "usr/local/bin/box64").canExecute()) {
            "Box64 не найден. Сначала пройди проверку Box64."
        }
        check(File(root, "usr/lib/jvm/java-17-openjdk-amd64/bin/java").canExecute()) {
            "Java 17 amd64 не найдена. Сначала установи Java."
        }

        val native = File(context.applicationInfo.nativeLibraryDir)
        val proot = File(native, "libproot.so")
        val loader = File(native, "libproot_loader.so")
        val loader32 = File(native, "libproot_loader32.so")
        check(proot.canExecute() && loader.canExecute() && loader32.canExecute()) {
            "Не найдены компоненты PRoot."
        }

        val script = """
            set -e
            export HOME=/root
            export TMPDIR=/tmp
            export DISPLAY=:0
            export GDK_BACKEND=x11
            export XDG_RUNTIME_DIR=/tmp/runtime-root
            export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
            export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
            export BOX64_DYNAREC=0
            # Go runtime binaries can hit "unknown caller pc" under user-mode
            # x86_64 translation when asynchronous signal preemption unwinds
            # translated frames. Disable async preemption and keep the updater
            # single-threaded as a narrowly scoped compatibility diagnostic.
            export GODEBUG=asyncpreemptoff=1
            export GOMAXPROCS=1
            export GOTRACEBACK=system
            export BOX64_LOG=1
            # Keep the complete GTK/WebKit dependency graph in one ABI.
            # The previous profile mixed x86_64 WebKit/libsoup with ARM64
            # GLib/GObject/GIO/GTK wrappers and failed during ELF relocation.
            # VimeWorld is amd64, so GTK, GLib, WebKit and their transitive
            # dependencies must all be loaded as amd64 guest libraries.
            export BOX64_NOGTK=1
            export BOX64_PREFER_EMULATED=1
            export BOX64_PREFER_WRAPPED=0
            export BOX64_WRAP_EGL=0
            export BOX64_EMULATED_LIBS=libgtk-3.so.0:libgdk-3.so.0:libglib-2.0.so.0:libgobject-2.0.so.0:libgio-2.0.so.0:libgmodule-2.0.so.0:libgthread-2.0.so.0:libgdk_pixbuf-2.0.so.0:libcairo.so.2:libcairo-gobject.so.2:libpango-1.0.so.0:libpangocairo-1.0.so.0:libpangoft2-1.0.so.0:libatk-1.0.so.0:libatk-bridge-2.0.so.0:libatspi.so.0:libwebkit2gtk-4.1.so.0:libjavascriptcoregtk-4.1.so.0:libsoup-3.0.so.0:libxslt.so.1:libxml2.so.2:libwebpdemux.so.2:libtasn1.so.6:libGL.so.1:libEGL.so.1:libGLX.so.0:libGLdispatch.so.0:libxcb-glx.so.0
            export BOX64_LD_LIBRARY_PATH=/lib/x86_64-linux-gnu:/usr/lib/x86_64-linux-gnu:/usr/lib/vimeworld
            export LD_LIBRARY_PATH=/lib/x86_64-linux-gnu:/usr/lib/x86_64-linux-gnu:/usr/lib/vimeworld
            export LIBGL_ALWAYS_SOFTWARE=1
            export LIBGL_DRIVERS_PATH=/usr/lib/x86_64-linux-gnu/dri
            export GDK_GL=disable
            export WEBKIT_DISABLE_COMPOSITING_MODE=1
            export WEBKIT_DISABLE_DMABUF_RENDERER=1
            # Disable WebKit's nested Linux sandbox inside Android PRoot.
            export WEBKIT_DISABLE_SANDBOX_THIS_IS_DANGEROUS=1
            export G_MESSAGES_DEBUG=all
            mkdir -p /tmp/runtime-root /tmp /var/tmp
            chmod 700 /tmp/runtime-root
            cleanup_vimeworld() {
                pkill -x WebKitWebProcess 2>/dev/null || true
                pkill -x WebKitNetworkProcess 2>/dev/null || true
                pkill -x vimeworld-launcher 2>/dev/null || true
            }
            trap cleanup_vimeworld EXIT INT TERM
            # PRoot may have been stopped while WebKit children survived. Clean
            # only this guest's known launcher process names before a new session.
            cleanup_vimeworld
            echo NEXUS_VIME_STALE_PROCESS_CLEANUP
            chmod 1777 /tmp /var/tmp
            echo NEXUS_VIME_PACKAGE_CHECK
            # Avoid apt/network work on repeat Play presses. Reinstall only when
            # the selected DEB hash/version or a required runtime package changed.
            if ! dpkg --print-foreign-architectures | grep -qx amd64; then
                dpkg --add-architecture amd64
                echo NEXUS_VIME_AMD64_MULTIARCH_ENABLED
            fi
            mkdir -p /tmp /var/tmp
            chmod 1777 /tmp /var/tmp
            export TMPDIR=/tmp
            test -d /tmp
            test -w /tmp
            DEB_SHA256="$(sha256sum /tmp/nexus-vimeworld.deb | awk '{print $1}')"
            EXPECTED_PACKAGE_VERSION="$(dpkg-deb -f /tmp/nexus-vimeworld.deb Version)"
            INSTALLED_PACKAGE_VERSION="$(dpkg-query -W -f='${'$'}{Version}' vimeworld-launcher 2>/dev/null || true)"
            INSTALLED_DEB_SHA256="$(cat /var/lib/nexus-vimeworld.deb.sha256 2>/dev/null || true)"
            DPKG_AUDIT="$(dpkg --audit 2>&1 || true)"
            PACKAGE_READY=1
            if ! dpkg -s vimeworld-launcher 2>/dev/null | grep -q '^Status: install ok installed'; then PACKAGE_READY=0; fi
            if [ "${'$'}INSTALLED_PACKAGE_VERSION" != "${'$'}EXPECTED_PACKAGE_VERSION" ] || [ "${'$'}INSTALLED_DEB_SHA256" != "${'$'}DEB_SHA256" ]; then PACKAGE_READY=0; fi
            if ! dpkg-query -W -f='${'$'}{Status}' libgtk-3-0:amd64 2>/dev/null | grep -q 'install ok installed'; then PACKAGE_READY=0; fi
            if ! dpkg-query -W -f='${'$'}{Status}' libwebkit2gtk-4.1-0:amd64 2>/dev/null | grep -q 'install ok installed'; then PACKAGE_READY=0; fi
            if ! test -e /usr/lib/x86_64-linux-gnu/libgtk-3.so.0 && ! test -e /lib/x86_64-linux-gnu/libgtk-3.so.0; then PACKAGE_READY=0; fi
            if ! test -e /usr/lib/x86_64-linux-gnu/libwebkit2gtk-4.1.so.0 && ! test -e /lib/x86_64-linux-gnu/libwebkit2gtk-4.1.so.0; then PACKAGE_READY=0; fi
            if ! dpkg-query -W -f='${'$'}{Status}' libasound2:amd64 2>/dev/null | grep -q 'install ok installed'; then PACKAGE_READY=0; fi
            if ! test -e /usr/lib/x86_64-linux-gnu/libasound.so.2 && ! test -e /lib/x86_64-linux-gnu/libasound.so.2; then PACKAGE_READY=0; fi
            if ! dpkg-query -W -f='${'$'}{Status}' libgl1-mesa-dri:amd64 2>/dev/null | grep -q 'install ok installed'; then PACKAGE_READY=0; fi
            if ! test -s /usr/lib/x86_64-linux-gnu/dri/swrast_dri.so; then PACKAGE_READY=0; fi
            if [ -n "${'$'}DPKG_AUDIT" ]; then PACKAGE_READY=0; fi
            if [ "${'$'}PACKAGE_READY" -eq 1 ]; then
                echo NEXUS_VIME_PACKAGES_CACHED
            else
                echo NEXUS_VIME_PACKAGE_DEPENDENCY_REPAIR
                apt-get -o Acquire::ForceIPv4=true -o Acquire::Retries=4 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 update
                apt-get -o Dpkg::Options::=--force-unsafe-io -y --no-install-recommends -f install
                if dpkg -s vimeworld-launcher 2>/dev/null | grep -q '^Status: install ok installed' && [ "${'$'}INSTALLED_PACKAGE_VERSION" = "${'$'}EXPECTED_PACKAGE_VERSION" ]; then
                    apt-get -o Dpkg::Options::=--force-unsafe-io -y --no-install-recommends install --reinstall /tmp/nexus-vimeworld.deb
                else
                    apt-get -o Dpkg::Options::=--force-unsafe-io -y --no-install-recommends install /tmp/nexus-vimeworld.deb
                fi
                echo NEXUS_VIME_AMD64_GUI_DEPENDENCY_CHECK
                if ! dpkg-query -W -f='${'$'}{Status}' libgtk-3-0:amd64 2>/dev/null | grep -q 'install ok installed' ||
                   ! dpkg-query -W -f='${'$'}{Status}' libwebkit2gtk-4.1-0:amd64 2>/dev/null | grep -q 'install ok installed'; then
                    apt-get -o Dpkg::Options::=--force-unsafe-io -y --no-install-recommends install libgtk-3-0:amd64 libwebkit2gtk-4.1-0:amd64
                fi
                echo NEXUS_VIME_AUDIO_DEPENDENCY_INSTALL
                if ! dpkg-query -W -f='${'$'}{Status}' libasound2:amd64 2>/dev/null | grep -q 'install ok installed'; then
                    apt-get -o Dpkg::Options::=--force-unsafe-io -y --no-install-recommends install libasound2:amd64
                fi
                echo NEXUS_VIME_MESA_SOFTWARE_RENDERER_INSTALL
                if ! dpkg-query -W -f='${'$'}{Status}' libgl1-mesa-dri:amd64 2>/dev/null | grep -q 'install ok installed'; then
                    apt-get -o Dpkg::Options::=--force-unsafe-io -y --no-install-recommends install libgl1-mesa-dri:amd64
                fi
                test -s /usr/lib/x86_64-linux-gnu/dri/swrast_dri.so
                test -e /usr/lib/x86_64-linux-gnu/libgtk-3.so.0 || test -e /lib/x86_64-linux-gnu/libgtk-3.so.0
                test -e /usr/lib/x86_64-linux-gnu/libwebkit2gtk-4.1.so.0 || test -e /lib/x86_64-linux-gnu/libwebkit2gtk-4.1.so.0
                test -e /usr/lib/x86_64-linux-gnu/libasound.so.2 || test -e /lib/x86_64-linux-gnu/libasound.so.2
                echo "${'$'}DEB_SHA256" > /var/lib/nexus-vimeworld.deb.sha256
                DPKG_AUDIT="$(dpkg --audit 2>&1 || true)"
                if [ -n "${'$'}DPKG_AUDIT" ]; then echo "${'$'}DPKG_AUDIT"; exit 42; fi
            fi
            echo NEXUS_VIME_AMD64_GTK_WEBKIT_READY
            echo NEXUS_VIME_AUDIO_X86_64_OK
            dpkg -s vimeworld-launcher | grep '^Status:'
            dpkg -s vimeworld-launcher | grep '^Status:'
            test -x /usr/lib/vimeworld/vimeworld-launcher
            # Follow the official Debian launcher wrapper's self-update layout:
            # it copies the binary to a writable per-user directory before exec.
            # Run that copied x86_64 binary through Box64 (the wrapper itself is
            # a shell script and cannot be executed by Box64 as an ELF target).
            APP_DIR="${'$'}{XDG_DATA_HOME:-${'$'}HOME/.local/share}/vimeworld-launcher"
            APP_BIN="${'$'}APP_DIR/vimeworld-launcher"
            PACKAGE_VERSION="${'$'}(cat /usr/lib/vimeworld/version 2>/dev/null || echo unknown)"
            STAMP="${'$'}APP_DIR/.package-version"
            mkdir -p "${'$'}APP_DIR"
            if [ ! -x "${'$'}APP_BIN" ] || [ "${'$'}(cat "${'$'}STAMP" 2>/dev/null || true)" != "${'$'}PACKAGE_VERSION" ]; then
                cp /usr/lib/vimeworld/vimeworld-launcher "${'$'}APP_BIN.tmp"
                chmod 755 "${'$'}APP_BIN.tmp"
                mv -f "${'$'}APP_BIN.tmp" "${'$'}APP_BIN"
                printf '%s\n' "${'$'}PACKAGE_VERSION" > "${'$'}STAMP"
            fi
            test -x "${'$'}APP_BIN"
            echo "NEXUS_VIME_ENTRY=${'$'}APP_BIN"
            readelf -h "${'$'}APP_BIN" | grep -E 'Class:|Machine:' || true
            echo NEXUS_VIME_LAUNCH_BEGIN
            BOX64_LOG_FILE=/tmp/nexus-vime-box64.log
            : > "${'$'}BOX64_LOG_FILE"
            /usr/local/bin/box64 "${'$'}APP_BIN" > "${'$'}BOX64_LOG_FILE" 2>&1 &
            VIME_PID=${'$'}!
            WINDOW_FOUND=0
            WINDOW_TREE=""
            # A live process is not enough: wait for a real top-level X11 window.
            for attempt in ${'$'}(seq 1 90); do
                if ! kill -0 "${'$'}VIME_PID" 2>/dev/null; then
                    break
                fi
                WINDOW_TREE="$(DISPLAY=:0 xwininfo -root -tree -all 2>&1 || true)"
                # Inspect child-window records only. The X11 root/display itself
                # must never satisfy the application-window readiness check.
                if printf '%s\n' "${'$'}WINDOW_TREE" | awk '
                    /^[[:space:]]*0x[0-9a-fA-F]+/ {
                        if (match(${'$'}0, /[0-9]+x[0-9]+[+-]/)) {
                            geometry = substr(${'$'}0, RSTART, RLENGTH)
                            split(geometry, dimensions, /x|[+-]/)
                            if (dimensions[1] >= 300 && dimensions[2] >= 200) {
                                print "NEXUS_WINDOW_SIZE_OK"
                                exit
                            }
                        }
                    }
                ' | grep -q '^NEXUS_WINDOW_SIZE_OK$'; then
                    WINDOW_FOUND=1
                    break
                fi
                sleep 1
            done
            echo NEXUS_VIME_X11_WINDOW_TREE_BEGIN
            printf '%s\\n' "${'$'}WINDOW_TREE"
            echo NEXUS_VIME_X11_WINDOW_TREE_END
            echo NEXUS_VIME_X11_ROOT_PROPERTIES_BEGIN
            DISPLAY=:0 xprop -root _NET_CLIENT_LIST _NET_CLIENT_LIST_STACKING _NET_ACTIVE_WINDOW 2>&1 || true
            echo NEXUS_VIME_X11_ROOT_PROPERTIES_END
            echo NEXUS_VIME_X11_SOCKET_CHECK_BEGIN
            ls -la /tmp/.X11-unix 2>&1 || true
            DISPLAY=:0 xdpyinfo 2>&1 | grep -E 'name of display|dimensions:|depth of root window' || true
            echo NEXUS_VIME_X11_SOCKET_CHECK_END
            echo NEXUS_VIME_PROCESS_TREE_BEGIN
            echo "--- ps snapshot"
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo "--- launcher proc status"
            if [ -r "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/task/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo "--- direct child snapshots"
            for child in $(cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/task/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child"
                if [ -r "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/task/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo "--- direct child snapshots"
            for child in $(cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/task/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child"
                if [ -r "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/task/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo "--- direct child snapshots"
            for child in $(cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/task/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child"
                if [ -r "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/task/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo "--- direct child snapshots"
            for child in $(cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/task/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child"
                if [ -r "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/task/${'
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/task/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo "--- direct child snapshots"
            for child in $(cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/task/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child"
                if [ -r "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/task/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo "--- direct child snapshots"
            for child in $(cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/task/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child"
                if [ -r "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/task/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo "--- direct child snapshots"
            for child in $(cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/task/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child"
                if [ -r "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN
            printf 'kernel='; uname -a
            printf 'userns='; readlink /proc/self/ns/user 2>&1 || true
            printf 'unprivileged_userns='; cat /proc/sys/kernel/unprivileged_userns_clone 2>&1 || true
            printf 'max_user_namespaces='; cat /proc/sys/user/max_user_namespaces 2>&1 || true
            printf 'bwrap='; command -v bwrap 2>&1 || true
            bwrap --version 2>&1 || true
            dpkg-query -W bubblewrap 2>&1 || true
            echo NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo NEXUS_VIME_MAIN_PROCESS_STATUS_END
            echo NEXUS_VIME_WEBKIT_LOGS_BEGIN
            for log in /tmp/webkit* /tmp/WebKit* /root/.local/share/vimeworld-launcher/*.log; do
                if [ -f "${'$'}log" ]; then echo "--- ${'$'}log"; tail -n 80 "${'$'}log"; fi
            done
            echo NEXUS_VIME_WEBKIT_LOGS_END
            echo NEXUS_VIME_GTK_MODE=BOX64_EMULATED_X86_64_COHERENT_STACK
            echo NEXUS_VIME_BOX64_LOG_BEGIN
            tail -n 120 /tmp/nexus-vime-box64.log 2>&1 || true
            echo NEXUS_VIME_BOX64_LOG_END
            if [ "${'$'}WINDOW_FOUND" -eq 1 ]; then
                echo NEXUS_VIME_WINDOW_READY
            else
                echo NEXUS_VIME_WINDOW_MISSING
            fi
            wait "${'$'}VIME_PID"
        """.trimIndent()

        val command = listOf(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", debFile.absolutePath + ":/tmp/nexus-vimeworld.deb",
            "/bin/sh", "-lc", script
        )
        progress("Устанавливаю официальный пакет и запускаю VimeWorld через Box64...")
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()

        val output = StringBuilder()
        val launchReady = CountDownLatch(1)
        val windowReady = CountDownLatch(1)
        val reader = Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(output) {
                            output.appendLine(line)
                            if (output.length > 48_000) output.delete(0, output.length - 36_000)
                            lastOutput = output.toString()
                        }
                        if (line.contains("NEXUS_VIME_LAUNCH_BEGIN")) launchReady.countDown()
                        if (line.contains("NEXUS_VIME_WINDOW_READY") ||
                            line.contains("NEXUS_VIME_WINDOW_MISSING")) windowReady.countDown()
                        if (ShortLog.isImportant(line) ||
                            line.contains("NEXUS_VIME_WINDOW_") ||
                            line.contains("NEXUS_VIME_X11_WINDOW_TREE")) {
                            progress(ShortLog.compact(line, 1, 220))
                        }
                    }
                }
            } catch (e: InterruptedIOException) {
                // A cancelled Activity may close the process stream while this
                // daemon reader is blocked. This is shutdown, not a fatal crash.
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_INTERRUPTED: " + (e.message ?: "stream closed"))
                    lastOutput = output.toString()
                }
                Thread.currentThread().interrupt()
            } catch (e: IOException) {
                synchronized(output) {
                    output.appendLine("NEXUS_LOG_READER_IO_ERROR: " + (e.message ?: e.javaClass.simpleName))
                    lastOutput = output.toString()
                }
            } finally {
                launchReady.countDown()
            }
        }.apply { isDaemon = true; name = "nexus-vimeworld-launch-log"; start() }

        if (!launchReady.await(20, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка зависимостей VimeWorld превысила 20 минут.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val prelaunchLog = synchronized(output) { output.toString() }
        if (!prelaunchLog.contains("NEXUS_VIME_LAUNCH_BEGIN")) {
            reader.join(1500)
            error("Не удалось подготовить официальный пакет VimeWorld.\\n" + ShortLog.compact(prelaunchLog, 24, 3_200))
        }
        if (!windowReady.await(100, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 100 секунд.\\n" +
                diagnosticSummary(synchronized(output) { output.toString() }))
        }
        val windowLog = synchronized(output) { output.toString() }
        if (!windowLog.contains("NEXUS_VIME_WINDOW_READY")) {
            process.destroyForcibly()
            reader.join(1500)
            error("Процесс VimeWorld работает, но окно X11 не создано.\\n" + diagnosticSummary(windowLog))
        }
        if (process.waitFor(15, TimeUnit.SECONDS) || !process.isAlive) {
            reader.join(1500)
            val earlyLog = synchronized(output) { output.toString() }
            error("VimeWorld закрылся после создания окна. Код: " +
                process.exitValue() + ".\\n" + diagnosticSummary(earlyLog))
        }

        gameProcess = process
        val log = synchronized(output) { output.toString() }
        Result(true, buildString {
            appendLine("Окно VimeWorld обнаружено в X11.")
            appendLine("Запуск: Box64 -> /root/.local/share/vimeworld-launcher/vimeworld-launcher")
            appendLine("Дисплей: Xvfb :0 / VNC 127.0.0.1:5900")
            appendLine("Проверка содержимого окна и игрового кадра ещё требуется.")
            appendLine()
            append(ShortLog.compact(log, 36, 4500))
        })
    }.getOrElse {
        Result(false, "Ошибка запуска VimeWorld: " + (it.message ?: it.javaClass.simpleName) +
            "\n" + diagnosticSummary(lastOutput))
    }

    fun isRunning(): Boolean = gameProcess?.isAlive == true

    fun stop() {
        gameProcess?.destroy()
        gameProcess = null
    }

    fun logs(): String = lastOutput
}

