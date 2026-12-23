package com.nexus.vime

import android.content.Context
import android.app.ActivityManager
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit

/** Starts an ARM64 Xvfb + x11vnc server inside Debian, bound to localhost only. */
object LinuxDisplayProvisioner {
    data class Result(val ok: Boolean, val report: String)
    @Volatile private var server: Process? = null
    @Volatile private var serverLog: String = ""

    @Synchronized
    fun start(context: Context, progress: (String) -> Unit = {}): Result = runCatching {
        if (isReady()) return Result(true, "Linux display уже запущен.\nVNC: 127.0.0.1:5900")
        server?.takeIf { it.isAlive }?.destroy()
        server = null
        check(DebianRootfsProvisioner.installed(context)) { "Сначала установи Debian ARM64." }
        val root = DebianRootfsProvisioner.rootfs(context)
        val memory = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        memory.getMemoryInfo(memoryInfo)
        val compactDisplay = memoryInfo.totalMem <= 5L * 1024L * 1024L * 1024L
        val displayWidth = if (compactDisplay) 960 else 1280
        val displayHeight = if (compactDisplay) 540 else 720
        val native = File(context.applicationInfo.nativeLibraryDir)
        val proot = File(native, "libproot.so")
        val loader = File(native, "libproot_loader.so")
        val loader32 = File(native, "libproot_loader32.so")
        check(proot.canExecute() && loader.canExecute() && loader32.canExecute()) {
            "Не найдены компоненты PRoot."
        }
        File(root, "tmp").apply { check(mkdirs() || isDirectory) }
        File(root, "var/tmp").apply { check(mkdirs() || isDirectory) }

        val script = """
            set -eu
            export DEBIAN_FRONTEND=noninteractive
            export TMPDIR=/tmp
            export HOME=/root
            mkdir -p /tmp /var/tmp
            chmod 1777 /tmp /var/tmp || true
            if ! command -v Xvfb >/dev/null 2>&1 || ! command -v x11vnc >/dev/null 2>&1 || ! command -v xwininfo >/dev/null 2>&1 || ! command -v openbox >/dev/null 2>&1; then
                echo NEXUS_DISPLAY_PACKAGES_INSTALL
                apt-get -o Acquire::ForceIPv4=true -o Acquire::Retries=4 update
                # A previous Java -version check can pass while java.security is
                # still missing. Repair it before apt configures ca-certificates-java.
                JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
                JAVA_CONF=${'$'}JAVA_HOME/conf
                JAVA_SECURITY=/etc/java-17-openjdk/security/java.security
                if test -x ${'$'}JAVA_HOME/bin/java && test -x /usr/local/bin/box64; then
                    if ! test -s ${'$'}JAVA_SECURITY; then
                        echo NEXUS_DISPLAY_JAVA_SECURITY_FILE_MISSING
                        cd /tmp
                        apt-get download openjdk-17-jre-headless:amd64
                        JAVA_DEB=${'$'}(find /tmp -maxdepth 1 -type f -name 'openjdk-17-jre-headless_*_amd64.deb' | head -n 1)
                        test -n ${'$'}JAVA_DEB
                        dpkg-deb -x ${'$'}JAVA_DEB /
                        rm -f ${'$'}JAVA_DEB
                    fi
                    if ! test -r ${'$'}JAVA_CONF/security/java.security; then
                        if test -d ${'$'}JAVA_CONF && ! test -L ${'$'}JAVA_CONF; then
                            mv ${'$'}JAVA_CONF ${'$'}JAVA_HOME/conf.nexus-backup
                        else
                            rm -f ${'$'}JAVA_CONF
                        fi
                        ln -s /etc/java-17-openjdk ${'$'}JAVA_CONF
                    fi
                    test -s ${'$'}JAVA_SECURITY
                    /usr/local/bin/box64 ${'$'}JAVA_HOME/bin/java -XshowSettings:security -version >/tmp/nexus-display-java-security.log 2>&1
                    grep -q 'security.provider.1' /tmp/nexus-display-java-security.log
                    echo NEXUS_DISPLAY_JAVA_SECURITY_OK
                fi
                apt-get -o Dpkg::Options::=--force-unsafe-io -o Dpkg::Options::=--no-triggers install -y --no-install-recommends \
                    xvfb x11vnc x11-utils xterm dbus-x11 fonts-dejavu-core openbox
            fi
            command -v Xvfb
            command -v x11vnc
            command -v xwininfo
            # Clean up display processes left behind if Android previously stopped PRoot.
            pkill -x x11vnc 2>/dev/null || true
            pkill -x openbox 2>/dev/null || true
            pkill -x Xvfb 2>/dev/null || true
            rm -f /tmp/nexus-xvfb.pid /tmp/nexus-x11vnc.pid /tmp/.X0-lock /tmp/.X11-unix/X0
            mkdir -p /tmp/.X11-unix
            chmod 1777 /tmp/.X11-unix || true
            : > /tmp/nexus-xvfb.log
            echo NEXUS_DISPLAY_SCRIPT_REV=2026-12-21-r6
            echo NEXUS_XVFB_START
            Xvfb :0 -screen 0 ${displayWidth}x${displayHeight}x24 -ac -nolisten tcp -extension MIT-SHM +render -noreset >/tmp/nexus-xvfb.log 2>&1 &
            XVFB_PID=$!
            echo "${'$'}XVFB_PID" > /tmp/nexus-xvfb.pid
            sleep 2
            if ! kill -0 "${'$'}XVFB_PID" 2>/dev/null; then
                echo NEXUS_XVFB_PROCESS_EXITED
                cat /tmp/nexus-xvfb.log 2>&1 || true
                exit 31
            fi
            if ! DISPLAY=:0 xdpyinfo >/dev/null 2>&1; then
                echo NEXUS_XVFB_XDPYINFO_FAILED
                cat /tmp/nexus-xvfb.log 2>&1 || true
                ls -la /tmp/.X11-unix /tmp/.X0-lock 2>&1 || true
                exit 32
            fi
            # Xvfb is only an X server, not a desktop. Start a lightweight EWMH
            # window manager so GTK can negotiate real top-level window geometry.
            echo NEXUS_OPENBOX_START
            openbox --sm-disable >/tmp/nexus-openbox.log 2>&1 &
            OPENBOX_PID=$!
            OPENBOX_READY=0
            for attempt in $(seq 1 10); do
                if ! kill -0 "$OPENBOX_PID" 2>/dev/null; then break; fi
                if DISPLAY=:0 xprop -root _NET_SUPPORTING_WM_CHECK 2>/dev/null | grep -q 'window id'; then
                    OPENBOX_READY=1
                    break
                fi
                sleep 1
            done
            if [ "$OPENBOX_READY" -ne 1 ]; then
                echo NEXUS_OPENBOX_FAILED
                tail -n 20 /tmp/nexus-openbox.log 2>/dev/null || true
                exit 33
            fi
            echo NEXUS_OPENBOX_READY
            echo NEXUS_XVFB_READY
            echo NEXUS_VNC_START
            x11vnc -display :0 -forever -shared -nopw -rfbport 5900 -listen 127.0.0.1 -noipv6 -noshm -noxdamage -repeat &
            VNC_PID=$!
            echo "${'$'}VNC_PID" > /tmp/nexus-x11vnc.pid
            cleanup() {
                kill "${'
                rm -f /tmp/nexus-xvfb.pid /tmp/nexus-x11vnc.pid
            }
            trap cleanup EXIT INT TERM
            wait "${'$'}VNC_PID"
        """.trimIndent()

        progress("Запускаю Linux-графику: устанавливаю Xvfb и VNC...")
        val process = ProcessBuilder(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys", "/bin/sh", "-lc", script
        ).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()
        server = process
        val log = StringBuilder()
        serverLog = ""
        Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(log) {
                            log.appendLine(line)
                            if (log.length > 20000) log.delete(0, log.length - 15000)
                            serverLog = log.toString()
                        }
                        runCatching { progress(line.take(160)) }
                    }
                }
            } catch (_: java.io.IOException) {
                // Destroying the child process closes its pipe. This is expected during
                // startup failure/stop and must never crash the Android application.
            } catch (_: IllegalStateException) {
                // The log collector may finish while the UI owner is shutting down.
            }
        }.apply { isDaemon = true; name = "nexus-linux-display-log"; start() }

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(180)
        var connected = false
        while (System.nanoTime() < deadline && process.isAlive) {
            if (portOpen()) { connected = true; break }
            Thread.sleep(500)
        }
        if (!connected) {
            val report = "Linux display не поднялся. PRoot exit: " +
                (if (process.isAlive) "процесс работает, порт не открылся" else process.exitValue()) +
                "\n\n" + serverLog
            process.destroy()
            server = null
            error(report)
        }
        Result(true, "Xvfb: ${displayWidth}x${displayHeight}x24 запущен\nРежим: ${if (compactDisplay) "компактный для устройств с 4–5 ГБ RAM" else "стандартный"}\nx11vnc: 127.0.0.1:5900\nЭкран: пустой, ожидает окно VimeWorld\n" + serverLog)
    }.getOrElse { Result(false, "Ошибка Linux display: " + (it.message ?: it.javaClass.simpleName)) }

    fun isReady(): Boolean = (server?.isAlive == true) && portOpen()

    private fun portOpen(): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", 5900), 250); true }
    }.getOrDefault(false)

    @Synchronized
    fun stop() {
        server?.destroy()
        server = null
    }
}

}VNC_PID" "${'
                rm -f /tmp/nexus-xvfb.pid /tmp/nexus-x11vnc.pid
            }
            trap cleanup EXIT INT TERM
            wait "${'$'}VNC_PID"
        """.trimIndent()

        progress("Запускаю Linux-графику: устанавливаю Xvfb и VNC...")
        val process = ProcessBuilder(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys", "/bin/sh", "-lc", script
        ).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()
        server = process
        val log = StringBuilder()
        serverLog = ""
        Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(log) {
                            log.appendLine(line)
                            if (log.length > 20000) log.delete(0, log.length - 15000)
                            serverLog = log.toString()
                        }
                        runCatching { progress(line.take(160)) }
                    }
                }
            } catch (_: java.io.IOException) {
                // Destroying the child process closes its pipe. This is expected during
                // startup failure/stop and must never crash the Android application.
            } catch (_: IllegalStateException) {
                // The log collector may finish while the UI owner is shutting down.
            }
        }.apply { isDaemon = true; name = "nexus-linux-display-log"; start() }

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(180)
        var connected = false
        while (System.nanoTime() < deadline && process.isAlive) {
            if (portOpen()) { connected = true; break }
            Thread.sleep(500)
        }
        if (!connected) {
            val report = "Linux display не поднялся. PRoot exit: " +
                (if (process.isAlive) "процесс работает, порт не открылся" else process.exitValue()) +
                "\n\n" + serverLog
            process.destroy()
            server = null
            error(report)
        }
        Result(true, "Xvfb: ${displayWidth}x${displayHeight}x24 запущен\nРежим: ${if (compactDisplay) "компактный для устройств с 4–5 ГБ RAM" else "стандартный"}\nx11vnc: 127.0.0.1:5900\nЭкран: пустой, ожидает окно VimeWorld\n" + serverLog)
    }.getOrElse { Result(false, "Ошибка Linux display: " + (it.message ?: it.javaClass.simpleName)) }

    fun isReady(): Boolean = (server?.isAlive == true) && portOpen()

    private fun portOpen(): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", 5900), 250); true }
    }.getOrDefault(false)

    @Synchronized
    fun stop() {
        server?.destroy()
        server = null
    }
}

}OPENBOX_PID" "${'
                rm -f /tmp/nexus-xvfb.pid /tmp/nexus-x11vnc.pid
            }
            trap cleanup EXIT INT TERM
            wait "${'$'}VNC_PID"
        """.trimIndent()

        progress("Запускаю Linux-графику: устанавливаю Xvfb и VNC...")
        val process = ProcessBuilder(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys", "/bin/sh", "-lc", script
        ).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()
        server = process
        val log = StringBuilder()
        serverLog = ""
        Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(log) {
                            log.appendLine(line)
                            if (log.length > 20000) log.delete(0, log.length - 15000)
                            serverLog = log.toString()
                        }
                        runCatching { progress(line.take(160)) }
                    }
                }
            } catch (_: java.io.IOException) {
                // Destroying the child process closes its pipe. This is expected during
                // startup failure/stop and must never crash the Android application.
            } catch (_: IllegalStateException) {
                // The log collector may finish while the UI owner is shutting down.
            }
        }.apply { isDaemon = true; name = "nexus-linux-display-log"; start() }

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(180)
        var connected = false
        while (System.nanoTime() < deadline && process.isAlive) {
            if (portOpen()) { connected = true; break }
            Thread.sleep(500)
        }
        if (!connected) {
            val report = "Linux display не поднялся. PRoot exit: " +
                (if (process.isAlive) "процесс работает, порт не открылся" else process.exitValue()) +
                "\n\n" + serverLog
            process.destroy()
            server = null
            error(report)
        }
        Result(true, "Xvfb: ${displayWidth}x${displayHeight}x24 запущен\nРежим: ${if (compactDisplay) "компактный для устройств с 4–5 ГБ RAM" else "стандартный"}\nx11vnc: 127.0.0.1:5900\nЭкран: пустой, ожидает окно VimeWorld\n" + serverLog)
    }.getOrElse { Result(false, "Ошибка Linux display: " + (it.message ?: it.javaClass.simpleName)) }

    fun isReady(): Boolean = (server?.isAlive == true) && portOpen()

    private fun portOpen(): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", 5900), 250); true }
    }.getOrDefault(false)

    @Synchronized
    fun stop() {
        server?.destroy()
        server = null
    }
}

}XVFB_PID" 2>/dev/null || true
                wait "${'
                rm -f /tmp/nexus-xvfb.pid /tmp/nexus-x11vnc.pid
            }
            trap cleanup EXIT INT TERM
            wait "${'$'}VNC_PID"
        """.trimIndent()

        progress("Запускаю Linux-графику: устанавливаю Xvfb и VNC...")
        val process = ProcessBuilder(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys", "/bin/sh", "-lc", script
        ).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()
        server = process
        val log = StringBuilder()
        serverLog = ""
        Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(log) {
                            log.appendLine(line)
                            if (log.length > 20000) log.delete(0, log.length - 15000)
                            serverLog = log.toString()
                        }
                        runCatching { progress(line.take(160)) }
                    }
                }
            } catch (_: java.io.IOException) {
                // Destroying the child process closes its pipe. This is expected during
                // startup failure/stop and must never crash the Android application.
            } catch (_: IllegalStateException) {
                // The log collector may finish while the UI owner is shutting down.
            }
        }.apply { isDaemon = true; name = "nexus-linux-display-log"; start() }

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(180)
        var connected = false
        while (System.nanoTime() < deadline && process.isAlive) {
            if (portOpen()) { connected = true; break }
            Thread.sleep(500)
        }
        if (!connected) {
            val report = "Linux display не поднялся. PRoot exit: " +
                (if (process.isAlive) "процесс работает, порт не открылся" else process.exitValue()) +
                "\n\n" + serverLog
            process.destroy()
            server = null
            error(report)
        }
        Result(true, "Xvfb: ${displayWidth}x${displayHeight}x24 запущен\nРежим: ${if (compactDisplay) "компактный для устройств с 4–5 ГБ RAM" else "стандартный"}\nx11vnc: 127.0.0.1:5900\nЭкран: пустой, ожидает окно VimeWorld\n" + serverLog)
    }.getOrElse { Result(false, "Ошибка Linux display: " + (it.message ?: it.javaClass.simpleName)) }

    fun isReady(): Boolean = (server?.isAlive == true) && portOpen()

    private fun portOpen(): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", 5900), 250); true }
    }.getOrDefault(false)

    @Synchronized
    fun stop() {
        server?.destroy()
        server = null
    }
}

}VNC_PID" "${'
                rm -f /tmp/nexus-xvfb.pid /tmp/nexus-x11vnc.pid
            }
            trap cleanup EXIT INT TERM
            wait "${'$'}VNC_PID"
        """.trimIndent()

        progress("Запускаю Linux-графику: устанавливаю Xvfb и VNC...")
        val process = ProcessBuilder(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys", "/bin/sh", "-lc", script
        ).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()
        server = process
        val log = StringBuilder()
        serverLog = ""
        Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(log) {
                            log.appendLine(line)
                            if (log.length > 20000) log.delete(0, log.length - 15000)
                            serverLog = log.toString()
                        }
                        runCatching { progress(line.take(160)) }
                    }
                }
            } catch (_: java.io.IOException) {
                // Destroying the child process closes its pipe. This is expected during
                // startup failure/stop and must never crash the Android application.
            } catch (_: IllegalStateException) {
                // The log collector may finish while the UI owner is shutting down.
            }
        }.apply { isDaemon = true; name = "nexus-linux-display-log"; start() }

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(180)
        var connected = false
        while (System.nanoTime() < deadline && process.isAlive) {
            if (portOpen()) { connected = true; break }
            Thread.sleep(500)
        }
        if (!connected) {
            val report = "Linux display не поднялся. PRoot exit: " +
                (if (process.isAlive) "процесс работает, порт не открылся" else process.exitValue()) +
                "\n\n" + serverLog
            process.destroy()
            server = null
            error(report)
        }
        Result(true, "Xvfb: ${displayWidth}x${displayHeight}x24 запущен\nРежим: ${if (compactDisplay) "компактный для устройств с 4–5 ГБ RAM" else "стандартный"}\nx11vnc: 127.0.0.1:5900\nЭкран: пустой, ожидает окно VimeWorld\n" + serverLog)
    }.getOrElse { Result(false, "Ошибка Linux display: " + (it.message ?: it.javaClass.simpleName)) }

    fun isReady(): Boolean = (server?.isAlive == true) && portOpen()

    private fun portOpen(): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", 5900), 250); true }
    }.getOrDefault(false)

    @Synchronized
    fun stop() {
        server?.destroy()
        server = null
    }
}

}OPENBOX_PID" "${'
                rm -f /tmp/nexus-xvfb.pid /tmp/nexus-x11vnc.pid
            }
            trap cleanup EXIT INT TERM
            wait "${'$'}VNC_PID"
        """.trimIndent()

        progress("Запускаю Linux-графику: устанавливаю Xvfb и VNC...")
        val process = ProcessBuilder(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys", "/bin/sh", "-lc", script
        ).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()
        server = process
        val log = StringBuilder()
        serverLog = ""
        Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(log) {
                            log.appendLine(line)
                            if (log.length > 20000) log.delete(0, log.length - 15000)
                            serverLog = log.toString()
                        }
                        runCatching { progress(line.take(160)) }
                    }
                }
            } catch (_: java.io.IOException) {
                // Destroying the child process closes its pipe. This is expected during
                // startup failure/stop and must never crash the Android application.
            } catch (_: IllegalStateException) {
                // The log collector may finish while the UI owner is shutting down.
            }
        }.apply { isDaemon = true; name = "nexus-linux-display-log"; start() }

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(180)
        var connected = false
        while (System.nanoTime() < deadline && process.isAlive) {
            if (portOpen()) { connected = true; break }
            Thread.sleep(500)
        }
        if (!connected) {
            val report = "Linux display не поднялся. PRoot exit: " +
                (if (process.isAlive) "процесс работает, порт не открылся" else process.exitValue()) +
                "\n\n" + serverLog
            process.destroy()
            server = null
            error(report)
        }
        Result(true, "Xvfb: ${displayWidth}x${displayHeight}x24 запущен\nРежим: ${if (compactDisplay) "компактный для устройств с 4–5 ГБ RAM" else "стандартный"}\nx11vnc: 127.0.0.1:5900\nЭкран: пустой, ожидает окно VimeWorld\n" + serverLog)
    }.getOrElse { Result(false, "Ошибка Linux display: " + (it.message ?: it.javaClass.simpleName)) }

    fun isReady(): Boolean = (server?.isAlive == true) && portOpen()

    private fun portOpen(): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", 5900), 250); true }
    }.getOrDefault(false)

    @Synchronized
    fun stop() {
        server?.destroy()
        server = null
    }
}

}XVFB_PID" 2>/dev/null || true
                rm -f /tmp/nexus-xvfb.pid /tmp/nexus-x11vnc.pid
            }
            trap cleanup EXIT INT TERM
            wait "${'$'}VNC_PID"
        """.trimIndent()

        progress("Запускаю Linux-графику: устанавливаю Xvfb и VNC...")
        val process = ProcessBuilder(
            proot.absolutePath, "-0", "--link2symlink", "-r", root.absolutePath, "-w", "/",
            "-b", "/dev", "-b", "/proc", "-b", "/sys", "/bin/sh", "-lc", script
        ).redirectErrorStream(true).apply {
            environment()["PROOT_LOADER"] = loader.absolutePath
            environment()["PROOT_LOADER_32"] = loader32.absolutePath
            environment()["PROOT_TMP_DIR"] = File(context.cacheDir, "proot-tmp").apply { mkdirs() }.absolutePath
            environment()["HOME"] = "/root"
            environment()["PATH"] = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
            environment()["LANG"] = "C.UTF-8"
        }.start()
        server = process
        val log = StringBuilder()
        serverLog = ""
        Thread {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        synchronized(log) {
                            log.appendLine(line)
                            if (log.length > 20000) log.delete(0, log.length - 15000)
                            serverLog = log.toString()
                        }
                        runCatching { progress(line.take(160)) }
                    }
                }
            } catch (_: java.io.IOException) {
                // Destroying the child process closes its pipe. This is expected during
                // startup failure/stop and must never crash the Android application.
            } catch (_: IllegalStateException) {
                // The log collector may finish while the UI owner is shutting down.
            }
        }.apply { isDaemon = true; name = "nexus-linux-display-log"; start() }

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(180)
        var connected = false
        while (System.nanoTime() < deadline && process.isAlive) {
            if (portOpen()) { connected = true; break }
            Thread.sleep(500)
        }
        if (!connected) {
            val report = "Linux display не поднялся. PRoot exit: " +
                (if (process.isAlive) "процесс работает, порт не открылся" else process.exitValue()) +
                "\n\n" + serverLog
            process.destroy()
            server = null
            error(report)
        }
        Result(true, "Xvfb: ${displayWidth}x${displayHeight}x24 запущен\nРежим: ${if (compactDisplay) "компактный для устройств с 4–5 ГБ RAM" else "стандартный"}\nx11vnc: 127.0.0.1:5900\nЭкран: пустой, ожидает окно VimeWorld\n" + serverLog)
    }.getOrElse { Result(false, "Ошибка Linux display: " + (it.message ?: it.javaClass.simpleName)) }

    fun isReady(): Boolean = (server?.isAlive == true) && portOpen()

    private fun portOpen(): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress("127.0.0.1", 5900), 250); true }
    }.getOrDefault(false)

    @Synchronized
    fun stop() {
        server?.destroy()
        server = null
    }
}

