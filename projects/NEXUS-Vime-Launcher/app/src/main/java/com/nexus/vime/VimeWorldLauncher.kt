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
            Triple("NEXUS_VIME_X11_WINDOW_TREE_BEGIN", "NEXUS_VIME_X11_WINDOW_TREE_END", 8),
            Triple("NEXUS_VIME_PROCESS_TREE_BEGIN", "NEXUS_VIME_PROCESS_TREE_END", 36),
            Triple("NEXUS_VIME_TIMELINE_BEGIN", "NEXUS_VIME_TIMELINE_END", 60),
            Triple("NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN", "NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_END", 6),
            Triple("NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN", "NEXUS_VIME_MAIN_PROCESS_STATUS_END", 6),
            Triple("NEXUS_VIME_RUNTIME_STATE_BEGIN", "NEXUS_VIME_RUNTIME_STATE_END", 48),
            Triple("NEXUS_VIME_WEBKIT_LOGS_BEGIN", "NEXUS_VIME_WEBKIT_LOGS_END", 8),
            Triple("NEXUS_VIME_PROCESS_FORENSICS_BEGIN", "NEXUS_VIME_PROCESS_FORENSICS_END", 30),
            Triple("NEXUS_VIME_BOX64_FAILURES_BEGIN", "NEXUS_VIME_BOX64_FAILURES_END", 18),
            Triple("NEXUS_VIME_BOX64_LOG_BEGIN", "NEXUS_VIME_BOX64_LOG_END", 12),
            Triple("NEXUS_VIME_OFFICIAL_ENTRYPOINT_BEGIN", "NEXUS_VIME_OFFICIAL_ENTRYPOINT_END", 18)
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

        val guiProbe = File(root, "tmp/nexus-vime-gui-probe.sh")
        guiProbe.parentFile?.mkdirs()
        context.assets.open("vimeworld-gui-probe.sh").use { input ->
            guiProbe.outputStream().use { output -> input.copyTo(output) }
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
            export GTK_USE_PORTAL=0
            export NO_AT_BRIDGE=1
            export GIO_USE_NETWORK_MONITOR=base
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
            sh /tmp/nexus-vime-gui-probe.sh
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
            mkdir -p "${'$'}APP_DIR" "${'$'}HOME/.config" "${'$'}HOME/.cache"
            SOURCE_BIN=/usr/lib/vimeworld/vimeworld-launcher
            if [ ! -x "${'$'}APP_BIN" ] || ! cmp -s "${'$'}SOURCE_BIN" "${'$'}APP_BIN" || [ "${'$'}(cat "${'$'}STAMP" 2>/dev/null || true)" != "${'$'}PACKAGE_VERSION" ]; then
                cp "${'$'}SOURCE_BIN" "${'$'}APP_BIN.tmp"
                chmod 755 "${'$'}APP_BIN.tmp"
                mv -f "${'$'}APP_BIN.tmp" "${'$'}APP_BIN"
                printf '%s\n' "${'$'}PACKAGE_VERSION" > "${'$'}STAMP"
            fi
            test -x "${'$'}APP_BIN"
            APP_WORKDIR=/usr/lib/vimeworld
            DESKTOP_FILE="$(find /usr/share/applications /usr/local/share/applications -maxdepth 2 -type f -iname '*vime*.desktop' -print 2>/dev/null | head -n 1)"
            if [ -n "${'$'}DESKTOP_FILE" ]; then
                DESKTOP_PATH="$(sed -n 's/^Path=//p' "${'$'}DESKTOP_FILE" | head -n 1)"
                if [ -n "${'$'}DESKTOP_PATH" ] && [ -d "${'$'}DESKTOP_PATH" ]; then APP_WORKDIR="${'$'}DESKTOP_PATH"; fi
            fi
            cd "${'$'}APP_WORKDIR"
            echo "NEXUS_VIME_ENTRY=${'$'}APP_BIN"
            echo "NEXUS_VIME_WORKDIR=${'$'}PWD"
            sha256sum "${'$'}SOURCE_BIN" "${'$'}APP_BIN" 2>/dev/null || true
            readelf -h "${'$'}APP_BIN" | grep -E 'Class:|Machine:' || true
            echo NEXUS_VIME_DEB_AUDIT_BEGIN
            echo '--- DEB metadata'
            for field in Package Version Architecture Depends Pre-Depends Recommends Suggests; do
                printf '%s=' "${'$'}field"
                timeout 3s dpkg-deb -f /tmp/nexus-vimeworld.deb "${'$'}field" 2>/dev/null | tr '\n' ' ' || true
                echo
            done
            echo '--- DEB payload'
            timeout 5s dpkg-deb -c /tmp/nexus-vimeworld.deb 2>&1 | sed -n '1,90p' || true
            echo '--- installed package files'
            timeout 5s dpkg-query -L vimeworld-launcher 2>&1 | sed -n '1,90p' || true
            echo '--- desktop launch metadata'
            grep -R -H -E '^(Exec|TryExec|Path|Terminal|DBusActivatable)=' /usr/share/applications /usr/local/share/applications 2>/dev/null | grep -i vime | head -n 20 || true
            echo '--- ELF dependencies'
            for elf in /usr/lib/vimeworld/vimeworld-launcher "${'$'}APP_BIN"; do
                [ -f "${'$'}elf" ] || continue
                echo "ELF=${'$'}elf"
                timeout 3s readelf -d "${'$'}elf" 2>&1 | grep -E 'NEEDED|RPATH|RUNPATH|SONAME' | head -n 80 || true
                timeout 3s readelf --version-info "${'$'}elf" 2>/dev/null | grep -oE 'GLIBC_[0-9.]+' | sort -Vu | tail -n 10 || true
            done
            echo '--- dependency status'
            dpkg-query -W -f='${'$'}{binary:Package}\t${'$'}{Version}\t${'$'}{Status}\n' 2>/dev/null | grep -E '^(vimeworld-launcher|libgtk-3-0:amd64|libwebkit2gtk-4.1-0:amd64|libasound2:amd64|libgl1-mesa-dri:amd64|libglib2.0-0:amd64|libx11-6:amd64|libxcb1:amd64)' || true
            echo NEXUS_VIME_DEB_AUDIT_END
# The WebKit probe runs before the game and may leave helper processes.
            # Stop them before launching VimeWorld so its own WebKit children survive.
            pkill -x WebKitWebDriver 2>/dev/null || true
            pkill -x WebKitWebProcess 2>/dev/null || true
            pkill -x WebKitNetworkProcess 2>/dev/null || true
            sleep 1
            # Record the X11 tree after the native probe has exited. This lets
            # readiness detect a newly-created app window even when PRoot/Box64
            # exposes a guest _NET_WM_PID that cannot be matched to host PIDs.
            BASELINE_WINDOW_IDS="$(DISPLAY=:0 xwininfo -root -tree 2>/dev/null | awk '/^[[:space:]]*0x[0-9a-fA-F]+/ {print $1}' | tr '\n' ' ')"
            echo "NEXUS_VIME_X11_BASELINE_IDS=${BASELINE_WINDOW_IDS}"
            echo NEXUS_VIME_LAUNCH_BEGIN
            BOX64_LOG_FILE=/tmp/nexus-vime-box64.log
            : > "${'$'}BOX64_LOG_FILE"
            /usr/local/bin/box64 "${'$'}APP_BIN" > "${'$'}BOX64_LOG_FILE" 2>&1 &
            VIME_PID=${'$'}!
            WINDOW_FOUND=0
            WINDOW_TREE=""
            WINDOW_OWNER_PID=""
            WINDOW_OWNER_ID=""
            # Require a sufficiently large X11 window whose _NET_WM_PID belongs
            # to VimeWorld or one of its descendants. A random WebKit probe window
            # or another stale X11 client must never mark the game as ready.
            for attempt in ${'$'}(seq 1 90); do
                if ! kill -0 "${'$'}VIME_PID" 2>/dev/null; then
                    echo "NEXUS_VIME_TIMELINE_PROCESS_EXITED elapsed=${'$'}{attempt}s pid=${'$'}VIME_PID"
                    break
                fi
                case "${'$'}attempt" in
                    1|10|20|30|40|50|60|70|80|90)
                        echo "NEXUS_VIME_TIMELINE_BEGIN elapsed=${'$'}{attempt}s pid=${'$'}VIME_PID"
                        ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}VIME_PID" 2>&1 || true
                        if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                            grep -E '^(State|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                            printf 'wchan='
                            timeout 2s cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || echo 'unavailable_or_timeout'
                            printf 'children='
                            for f in /proc/${'$'}VIME_PID/task/*/children; do timeout 2s cat "${'$'}f" 2>/dev/null || echo 'unavailable_or_timeout'; done
                            echo
                        fi
                        printf 'x11_window_count='
                        timeout 3s sh -c 'DISPLAY=:0 xwininfo -root -tree 2>/dev/null | grep -c child' || echo 'unavailable_or_timeout'
                        echo 'box64_recent:'
                        timeout 2s tail -n 8 /tmp/nexus-vime-box64.log 2>/dev/null || echo 'unavailable_or_timeout'
                        echo NEXUS_VIME_TIMELINE_END
                        ;;
                esac
                WINDOW_TREE="${'$'}(DISPLAY=:0 xwininfo -root -tree -all 2>&1 || true)"
                VIME_PIDS="${'$'}VIME_PID"
                for depth in 1 2 3 4 5 6; do
                    NEW_PIDS="${'$'}(ps -eo pid=,ppid= 2>/dev/null | awk -v parents=" ${'$'}VIME_PIDS " 'index(parents, " " ${'$'}2 " ") { print ${'$'}1 }')"
                    [ -n "${'$'}NEW_PIDS" ] || break
                    VIME_PIDS="${'$'}VIME_PIDS ${'$'}NEW_PIDS"
                done
                for WINDOW_ID in ${'$'}(printf '%s\n' "${'$'}WINDOW_TREE" | awk '/^[[:space:]]*0x[0-9a-fA-F]+/ {print ${'$'}1}'); do
                    WINDOW_LINE="${'$'}(printf '%s\n' "${'$'}WINDOW_TREE" | awk -v id="${'$'}WINDOW_ID" '${'$'}1 == id {print; exit}')"
                    WINDOW_GEOMETRY="${'$'}(printf '%s\n' "${'$'}WINDOW_LINE" | sed -nE 's/.* ([0-9]+x[0-9]+[+-].*)${'$'}/\1/p')"
                    [ -n "${'$'}WINDOW_GEOMETRY" ] || continue
                    WINDOW_WIDTH="${'$'}(printf '%s' "${'$'}WINDOW_GEOMETRY" | cut -d x -f 1)"
                    WINDOW_HEIGHT="${'$'}(printf '%s' "${'$'}WINDOW_GEOMETRY" | cut -d x -f 2 | sed 's/[+-].*//')"
                    [ "${'$'}WINDOW_WIDTH" -ge 300 ] 2>/dev/null || continue
                    [ "${'$'}WINDOW_HEIGHT" -ge 200 ] 2>/dev/null || continue
                    WINDOW_OWNER_PID="${'$'}(DISPLAY=:0 xprop -id "${'$'}WINDOW_ID" _NET_WM_PID 2>/dev/null | sed -nE 's/.* = ([0-9]+)${'$'}/\1/p')"
                    [ -n "${'$'}WINDOW_OWNER_PID" ] || continue
                    case " ${'$'}VIME_PIDS " in
                        *" ${'$'}WINDOW_OWNER_PID "*)
                            WINDOW_FOUND=1
                            WINDOW_OWNER_ID="${'$'}WINDOW_ID"
                            echo "NEXUS_VIME_WINDOW_OWNER_OK id=${'$'}WINDOW_ID pid=${'$'}WINDOW_OWNER_PID size=${'$'}{WINDOW_WIDTH}x${'$'}{WINDOW_HEIGHT}"
                            break
                            ;;
                    esac
                done
                # Fallback: PRoot may report guest PIDs in _NET_WM_PID while
                # ps outside the guest reports host PIDs. Accept only a NEW,
                # sufficiently large X11 window created after the clean baseline.
                if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                    for WINDOW_ID in ${'$'}(printf '%s\\n' "${'$'}WINDOW_TREE" | awk '/^[[:space:]]*0x[0-9a-fA-F]+/ {print ${'$'}1}'); do
                        case " ${'$'}BASELINE_WINDOW_IDS " in *" ${'$'}WINDOW_ID "*) continue ;; esac
                        WINDOW_LINE="${'$'}(printf '%s\\n' "${'$'}WINDOW_TREE" | awk -v id="${'$'}WINDOW_ID" '${'$'}1 == id {print; exit}')"
                        WINDOW_GEOMETRY="${'$'}(printf '%s\\n' "${'$'}WINDOW_LINE" | sed -nE 's/.* ([0-9]+x[0-9]+[+-].*)${'$'}/\\1/p')"
                        [ -n "${'$'}WINDOW_GEOMETRY" ] || continue
                        WINDOW_WIDTH="${'$'}(printf '%s' "${'$'}WINDOW_GEOMETRY" | cut -d x -f 1)"
                        WINDOW_HEIGHT="${'$'}(printf '%s' "${'$'}WINDOW_GEOMETRY" | cut -d x -f 2 | sed 's/[+-].*//')"
                        [ "${'$'}WINDOW_WIDTH" -ge 300 ] 2>/dev/null || continue
                        [ "${'$'}WINDOW_HEIGHT" -ge 200 ] 2>/dev/null || continue
                        WINDOW_OWNER_PID="${'$'}(DISPLAY=:0 xprop -id "${'$'}WINDOW_ID" _NET_WM_PID 2>/dev/null | sed -nE 's/.* = ([0-9]+)${'$'}/\\1/p')"
                        WINDOW_TITLE="${'$'}(DISPLAY=:0 xprop -id "${'$'}WINDOW_ID" _NET_WM_NAME WM_NAME WM_CLASS 2>/dev/null | tr '\\n' ';' | cut -c1-240)"
                        WINDOW_FOUND=1
                        WINDOW_OWNER_ID="${'$'}WINDOW_ID"
                        echo "NEXUS_VIME_WINDOW_NEW_TOPLEVEL_OK id=${'$'}WINDOW_ID pid=${'$'}{WINDOW_OWNER_PID:-unknown} size=${'$'}{WINDOW_WIDTH}x${'$'}{WINDOW_HEIGHT} metadata=${'$'}WINDOW_TITLE"
                        break
                    done
                fi
                [ "${'$'}WINDOW_FOUND" -eq 1 ] && break
                sleep 1
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}WINDOW_FOUND" -ne 1 ]; then
                    for WINDOW_ID in $(printf '%s\n' "${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}WINDOW_TREE" | awk '/^[[:space:]]*0x[0-9a-fA-F]+/ {print $1}'); do
                        case " ${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}BASELINE_WINDOW_IDS " in *" ${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}WINDOW_ID "*) continue ;; esac
                        WINDOW_LINE="$(printf '%s\n' "${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}WINDOW_TREE" | awk -v id="${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}WINDOW_ID" '$1 == id {print; exit}')"
                        WINDOW_GEOMETRY="$(printf '%s\n' "${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}WINDOW_LINE" | sed -nE 's/.* ([0-9]+x[0-9]+[+-].*)$/\1/p')"
                        [ -n "${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}WINDOW_GEOMETRY" ] || continue
                        WINDOW_WIDTH="$(printf '%s' "${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}WINDOW_GEOMETRY" | cut -d x -f 1)"
                        WINDOW_HEIGHT="$(printf '%s' "${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}WINDOW_GEOMETRY" | cut -d x -f 2 | sed 's/[+-].*//')"
                        [ "${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}WINDOW_WIDTH" -ge 300 ] 2>/dev/null || continue
                        [ "${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}WINDOW_HEIGHT" -ge 200 ] 2>/dev/null || continue
                        WINDOW_OWNER_PID="$(DISPLAY=:0 xprop -id "${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}WINDOW_ID" _NET_WM_PID 2>/dev/null | sed -nE 's/.* = ([0-9]+)$/\1/p')"
                        WINDOW_TITLE="$(DISPLAY=:0 xprop -id "${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}WINDOW_ID" _NET_WM_NAME WM_NAME WM_CLASS 2>/dev/null | tr '\n' ';' | cut -c1-240)"
                        WINDOW_FOUND=1
                        WINDOW_OWNER_ID="${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}WINDOW_ID"
                        echo "NEXUS_VIME_WINDOW_NEW_TOPLEVEL_OK id=${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}WINDOW_ID pid=${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}{WINDOW_OWNER_PID:-unknown} size=${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}{WINDOW_WIDTH}x${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}{WINDOW_HEIGHT} metadata=${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}WINDOW_TITLE"
                        break
                    done
                fi
                [ "${'
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

}WINDOW_FOUND" -eq 1 ] && break
                sleep 1
            done
            if [ "${'$'}WINDOW_FOUND" -ne 1 ]; then
                echo NEXUS_VIME_WINDOW_OWNER_NOT_FOUND
                echo "NEXUS_VIME_EXPECTED_PID=${'$'}VIME_PID"
                echo "NEXUS_VIME_DESCENDANT_PIDS=${'$'}VIME_PIDS"
            fi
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
            echo '--- ps snapshot'
            ps -efww 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64|bwrap|bubblewrap' | grep -v grep || true
            echo '--- launcher proc snapshot'
            echo '--- proc exe readlink bytes (0x00 would confirm a malformed /proc/self/exe target)'
            printf 'proc_exe_hex='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tx1 || true
            printf 'proc_exe_text='
            readlink -n "/proc/${'$'}VIME_PID/exe" 2>&1 | od -An -tc || true
            if [ -r "/proc/${'$'}VIME_PID/status" ]; then
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" || true
                printf 'cmdline='; tr '\\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
                printf '\\nchildren='; cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null || true
                printf 'wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            fi
            echo '--- direct child snapshots'
            for child in $(cat "/proc/${'$'}VIME_PID/task/${'$'}VIME_PID/children" 2>/dev/null); do
                echo "child_pid=${'$'}child"
                if [ -r "/proc/${'$'}child/status" ]; then
                    grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}child/status" || true
                    printf 'child_cmdline='; tr '\\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null || true
                    printf '\\nchild_wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                fi
            done
            echo NEXUS_VIME_PROCESS_TREE_END
            echo NEXUS_VIME_PROCESS_FORENSICS_BEGIN
            echo "launcher_pid=${'$'}{VIME_PID}"
            echo "launcher_alive=$(kill -0 "${'$'}{VIME_PID}" 2>/dev/null && echo yes || echo no)"
            echo "launcher_ps=$(ps -o pid=,ppid=,stat=,wchan:24=,comm= -p "${'$'}{VIME_PID}" 2>/dev/null || true)"
            echo "descendant_pid_list=${'$'}{VIME_PIDS}"
            for proc_pid in ${'$'}{VIME_PIDS}; do
                [ -d "/proc/${'$'}{proc_pid}" ] || { echo "proc_pid=${'$'}{proc_pid} gone"; continue; }
                echo "--- proc_pid=${'$'}{proc_pid}"
                grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}{proc_pid}/status" 2>/dev/null || true
                printf 'exe='; readlink "/proc/${'$'}{proc_pid}/exe" 2>/dev/null || true
                printf 'cmd='; tr '\000' ' ' < "/proc/${'$'}{proc_pid}/cmdline" 2>/dev/null | cut -c1-220
                printf 'wchan='; cat "/proc/${'$'}{proc_pid}/wchan" 2>/dev/null || true
                echo 'mapped_gui_libs:'
                grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|soup|X11|EGL|GL|cairo|pango)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 16 || true
                echo 'mapped_guest_libs:'
                grep -E '/(libgtk|libwebkit|libjavascriptcore|libglib|libgobject|libgio|libX11)' "/proc/${'$'}{proc_pid}/maps" 2>/dev/null | head -n 12 || true
            done
            echo NEXUS_VIME_PROCESS_FORENSICS_END
            echo NEXUS_VIME_BOX64_FAILURES_BEGIN
            grep -Ei 'error|failed|fatal|abort|segmentation|relocation|not found|unsupported|warning|assert|exception|signal' /tmp/nexus-vime-box64.log 2>/dev/null | tail -n 18 || true
            echo NEXUS_VIME_BOX64_FAILURES_END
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
            echo NEXUS_VIME_RUNTIME_STATE_BEGIN
            echo '--- process summary'
            ps -eo pid,ppid,stat,wchan:22,comm,args 2>&1 | grep -E 'vimeworld|WebKit|webkit|box64' | grep -v grep | head -n 18 || true
            grep -E '^(Name|State|Pid|PPid|Threads|VmRSS|VmSize):' "/proc/${'$'}VIME_PID/status" 2>/dev/null || true
            printf 'exe='; readlink "/proc/${'$'}VIME_PID/exe" 2>&1 || true
            printf 'cmdline='; tr '\000' ' ' < "/proc/${'$'}VIME_PID/cmdline" 2>/dev/null || true
            printf '\nmain_wchan='; cat "/proc/${'$'}VIME_PID/wchan" 2>/dev/null || true
            echo
            echo '--- children across all launcher threads'
            CHILDREN="$(for f in /proc/${'$'}VIME_PID/task/*/children; do cat "${'$'}f" 2>/dev/null; done | tr ' ' '\n' | sort -u | tr '\n' ' ')"
            printf 'children=%s\n' "${'$'}CHILDREN"
            for child in ${'$'}CHILDREN; do
                [ -r "/proc/${'$'}child/status" ] || continue
                printf 'child=%s ' "${'$'}child"
                grep -E '^(Name|State|PPid|Threads|VmRSS):' "/proc/${'$'}child/status" | tr '\n' ' '
                printf ' wchan='; cat "/proc/${'$'}child/wchan" 2>/dev/null || true
                printf ' cmd='; tr '\000' ' ' < "/proc/${'$'}child/cmdline" 2>/dev/null | cut -c1-180
                echo
            done
            echo '--- thread wait/syscall snapshot'
            for task in /proc/${'$'}VIME_PID/task/*; do
                [ -d "${'$'}task" ] || continue
                tid="${'$'}{task##*/}"
                comm="${'$'}(cat "${'$'}task/comm" 2>/dev/null || true)"
                state="${'$'}(awk '/^State:/{print ${'$'}2}' "${'$'}task/status" 2>/dev/null || true)"
                wchan="${'$'}(cat "${'$'}task/wchan" 2>/dev/null || true)"
                syscall="${'$'}(cat "${'$'}task/syscall" 2>/dev/null | cut -c1-120 || true)"
                printf 'tid=%s comm=%s state=%s wchan=%s syscall=%s\n' "${'$'}tid" "${'$'}comm" "${'$'}state" "${'$'}wchan" "${'$'}syscall"
            done | head -n 18
            echo '--- loaded GUI libraries'
            grep -E 'lib(gtk|gdk|glib|gobject|gio|webkit|javascriptcore|X11|EGL|GL|cairo|pango)' "/proc/${'$'}VIME_PID/maps" 2>/dev/null | awk '{print ${'$'}NF}' | sort -u | head -n 18 || true
            echo '--- relevant open descriptors'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                [ -e "${'$'}fd" ] || continue
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*|/tmp/.X11-unix/*|/dev/dri/*|/dev/fb*|pipe:*)
                        printf 'fd=%s target=%s\n' "${'$'}{fd##*/}" "${'$'}target"
                        ;;
                esac
            done | head -n 24
            echo '--- unix socket matches'
            for fd in /proc/${'$'}VIME_PID/fd/*; do
                target="${'$'}(readlink "${'$'}fd" 2>/dev/null || true)"
                case "${'$'}target" in
                    socket:*)
                        inode="${'$'}{target#socket:[}"
                        inode="${'$'}{inode%]}"
                        grep -F "${'$'}inode" /proc/net/unix 2>/dev/null | cut -c1-180 || true
                        ;;
                esac
            done | head -n 12
            echo '--- environment'
            tr '\000' '\n' < "/proc/${'$'}VIME_PID/environ" 2>/dev/null | grep -E '^(DISPLAY|GDK_BACKEND|WEBKIT|BOX64|G_MESSAGES_DEBUG|XDG_RUNTIME_DIR|GOMAXPROCS|GODEBUG)=' | cut -c1-180 | head -n 18 || true
            echo NEXUS_VIME_RUNTIME_STATE_END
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
                            if (output.length > 96_000) output.delete(0, output.length - 72_000)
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
        if (!windowReady.await(180, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            reader.join(1500)
            error("VimeWorld не создал окно X11 за 180 секунд.\\n" +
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

