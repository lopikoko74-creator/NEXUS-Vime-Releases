package com.nexus.vime

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit

/** Installs x86_64 OpenJDK in the ARM64 Debian guest and tests it through Box64. */
object JavaRuntimeProvisioner {
    data class Result(val ok: Boolean, val report: String)

    fun installAndTest(context: Context, progress: (String) -> Unit = {}): Result = runCatching {
        require(DebianRootfsProvisioner.installed(context)) { "Сначала установи Debian ARM64." }
        val root = DebianRootfsProvisioner.rootfs(context)
        val native = File(context.applicationInfo.nativeLibraryDir)
        val proot = File(native, "libproot.so")
        val loader = File(native, "libproot_loader.so")
        val loader32 = File(native, "libproot_loader32.so")
        check(proot.canExecute() && loader.canExecute() && loader32.canExecute()) {
            "Не найдены компоненты PRoot."
        }
        val box64 = File(root, "usr/local/bin/box64")
        check(box64.canExecute()) { "Box64 не найден. Сначала установи и проверь Box64." }
        File(root, "tmp").apply { check(mkdirs() || isDirectory) }
        File(root, "var/tmp").apply { check(mkdirs() || isDirectory) }

        val script = """
            set -eu
            export DEBIAN_FRONTEND=noninteractive
            export LANG=C.UTF-8
            export TMPDIR=/tmp
            mkdir -p /tmp /var/tmp
            chmod 1777 /tmp /var/tmp || true

            # Fast path for repeat Play presses: verify the installed runtime
            # through Box64 before touching apt or dpkg. This avoids network,
            # package-manager work and unnecessary storage writes on 4 GB tablets.
            if test -x /usr/lib/jvm/java-17-openjdk-amd64/bin/java && test -x /usr/local/bin/box64; then
                if /usr/local/bin/box64 /usr/lib/jvm/java-17-openjdk-amd64/bin/java -XshowSettings:security -version > /tmp/nexus-java-version.log 2>&1; then
                    if grep -qi 'openjdk version' /tmp/nexus-java-version.log && grep -q 'security.provider.1' /tmp/nexus-java-version.log; then
                        echo NEXUS_JAVA_X86_64_INSTALLED
                        grep -E -m 8 'openjdk version|security.provider.1|Error|Exception|NEXUS_' /tmp/nexus-java-version.log || true
                        echo NEXUS_JAVA_BOX64_OK
                        echo NEXUS_JAVA_INSTALL_COMPLETE
                        exit 0
                    fi
                fi
                echo NEXUS_JAVA_EXISTING_RUNTIME_FAILED
                cat /tmp/nexus-java-version.log 2>/dev/null || true
            fi

            echo NEXUS_JAVA_INSTALL_BEGIN
            dpkg --add-architecture amd64
            apt-get -o Acquire::ForceIPv4=true -o Acquire::Retries=4 -o Acquire::http::Timeout=30 -o Acquire::https::Timeout=30 update

            # Register the ARM64 Java shim BEFORE apt configures any amd64
            # packages. Their maintainer scripts may call java during install.
            cat > /usr/local/bin/java <<'NEXUS_JAVA_WRAPPER'
            #!/bin/sh
            exec /usr/local/bin/box64 /usr/lib/jvm/java-17-openjdk-amd64/bin/java "${'$'}@"
            NEXUS_JAVA_WRAPPER
            chmod 755 /usr/local/bin/java
            update-alternatives --install /usr/bin/java java /usr/local/bin/java 2000
            update-alternatives --set java /usr/local/bin/java

            # Repair and exercise Java's security subsystem BEFORE apt/dpkg
            # configures pending packages. A plain java -version does not load
            # java.security, so it is not a sufficient health check.
            JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
            JAVA_CONF=${'$'}JAVA_HOME/conf
            JAVA_SECURITY=/etc/java-17-openjdk/security/java.security
            if ! test -s ${'$'}JAVA_SECURITY; then
                echo NEXUS_JAVA_SECURITY_FILE_MISSING
                cd /tmp
                apt-get download openjdk-17-jre-headless:amd64
                JAVA_DEB=${'$'}(find /tmp -maxdepth 1 -type f -name 'openjdk-17-jre-headless_*_amd64.deb' | head -n 1)
                test -n ${'$'}JAVA_DEB
                dpkg-deb -x ${'$'}JAVA_DEB /
                rm -f ${'$'}JAVA_DEB
            fi
            if ! test -r ${'$'}JAVA_CONF/security/java.security; then
                echo NEXUS_JAVA_CONF_LINK_REPAIR
                if test -d ${'$'}JAVA_CONF && ! test -L ${'$'}JAVA_CONF; then
                    mv ${'$'}JAVA_CONF ${'$'}JAVA_HOME/conf.nexus-backup
                else
                    rm -f ${'$'}JAVA_CONF
                fi
                ln -s /etc/java-17-openjdk ${'$'}JAVA_CONF
            fi
            test -s ${'$'}JAVA_SECURITY
            test -r ${'$'}JAVA_CONF/security/java.security
            set +e
            /usr/local/bin/box64 ${'$'}JAVA_HOME/bin/java -XshowSettings:security -version > /tmp/nexus-java-security-preflight.log 2>&1
            JAVA_SECURITY_TEST=$?
            set -e
            grep -E -m 12 'openjdk version|security.provider.1|Error|Exception|NEXUS_|java.home|java.version' /tmp/nexus-java-security-preflight.log || true
            if test ${'$'}JAVA_SECURITY_TEST -ne 0 || ! grep -q 'security.provider.1' /tmp/nexus-java-security-preflight.log; then
                echo NEXUS_JAVA_SECURITY_PREFLIGHT_FAILED
                exit 1
            fi
            echo NEXUS_JAVA_SECURITY_PREFLIGHT_OK

            # apt may unpack OpenJDK but fail its postinst when java.security
            # cannot be resolved through Debian's java.home/conf symlink.
            set +e
            apt-get -o Dpkg::Options::=--force-unsafe-io -o Dpkg::Options::=--no-triggers install -y --no-upgrade --no-install-recommends openjdk-17-jre-headless:amd64
            APT_INSTALL_STATUS=${'$'}?
            set -e
            echo "NEXUS_JAVA_APT_INSTALL_EXIT=${'$'}APT_INSTALL_STATUS"

            JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
            JAVA_CONF=${'$'}JAVA_HOME/conf
            JAVA_SECURITY=/etc/java-17-openjdk/security/java.security
            if ! test -r ${'$'}JAVA_CONF/security/java.security; then
                echo NEXUS_JAVA_CONF_LINK_REPAIR
                if test -d ${'$'}JAVA_CONF && ! test -L ${'$'}JAVA_CONF; then
                    mv ${'$'}JAVA_CONF ${'$'}JAVA_HOME/conf.nexus-backup
                else
                    rm -f ${'$'}JAVA_CONF
                fi
                ln -s /etc/java-17-openjdk ${'$'}JAVA_CONF
            fi
            if ! test -s ${'$'}JAVA_SECURITY; then
                echo NEXUS_JAVA_SECURITY_FILE_MISSING
                cd /tmp
                apt-get download openjdk-17-jre-headless:amd64
                JAVA_DEB=${'$'}(find /tmp -maxdepth 1 -type f -name 'openjdk-17-jre-headless_*_amd64.deb' | head -n 1)
                test -n ${'$'}JAVA_DEB
                dpkg-deb -x ${'$'}JAVA_DEB /
                rm -f ${'$'}JAVA_DEB
            fi
            echo NEXUS_JAVA_POST_APT_VERIFY_BEGIN
            test -s ${'$'}JAVA_SECURITY || { echo NEXUS_JAVA_SECURITY_FILE_STILL_MISSING; exit 31; }
            test -r ${'$'}JAVA_CONF/security/java.security || { echo NEXUS_JAVA_SECURITY_NOT_READABLE; ls -la ${'$'}JAVA_HOME ${'$'}JAVA_CONF /etc/java-17-openjdk/security 2>&1 || true; exit 32; }
            echo NEXUS_JAVA_SECURITY_LAYOUT_OK
            ls -ld ${'$'}JAVA_CONF
            readlink -f ${'$'}JAVA_CONF || true
            ls -l ${'$'}JAVA_SECURITY
            set +e
            BOX64_LOG=1 /usr/local/bin/box64 ${'$'}JAVA_HOME/bin/java -XshowSettings:security -version > /tmp/nexus-java-settings.log 2>&1
            JAVA_TEST_EXIT=${'$'}?
            set -e
            echo "NEXUS_JAVA_SETTINGS_EXIT=${'$'}JAVA_TEST_EXIT"
            if test -f /tmp/nexus-java-settings.log; then
                grep -E -m 8 'openjdk version|security.provider.1|Error|Exception|java.home|java.version' /tmp/nexus-java-settings.log || true
            fi
            if test ${'$'}JAVA_TEST_EXIT -ne 0; then
                echo NEXUS_JAVA_BOX64_SETTINGS_FAILED
                grep -E -m 20 'openjdk version|security.provider.1|Error|Exception|NEXUS_|java.home|java.version' /tmp/nexus-java-settings.log || true
                exit ${'$'}JAVA_TEST_EXIT
            fi
            if ! grep -q 'security.provider.1' /tmp/nexus-java-settings.log; then
                echo NEXUS_JAVA_SECURITY_PROVIDER_MISSING
                grep -E -m 20 'openjdk version|security.provider.1|Error|Exception|NEXUS_|java.home|java.version' /tmp/nexus-java-settings.log || true
                exit 33
            fi
            grep -qi 'openjdk version' /tmp/nexus-java-settings.log || { echo NEXUS_JAVA_VERSION_MISSING; cat /tmp/nexus-java-settings.log; exit 34; }
            echo NEXUS_JAVA_BOX64_SETTINGS_OK
            dpkg --configure -a
            apt-get -f install -y
            dpkg-query -W -f='${'$'}{Status}\n' ca-certificates-java openjdk-17-jre-headless:amd64
            test -s /etc/ssl/certs/java/cacerts
            echo NEXUS_JAVA_CERTIFICATES_OK
            test -x ${'$'}JAVA_HOME/bin/java
            file ${'$'}JAVA_HOME/bin/java
            readelf -h ${'$'}JAVA_HOME/bin/java | grep -E 'Class:|Machine:'
            readelf -h ${'$'}JAVA_HOME/bin/java | grep -q 'Machine:.*Advanced Micro Devices X86-64'
            echo NEXUS_JAVA_X86_64_INSTALLED
            /usr/local/bin/box64 ${'$'}JAVA_HOME/bin/java -version > /tmp/nexus-java-version.log 2>&1
            cat /tmp/nexus-java-version.log
            grep -qi 'openjdk version' /tmp/nexus-java-version.log
            echo NEXUS_JAVA_BOX64_OK
            cat > /tmp/T.java <<'NEXUS_JAVA_SMOKE'
            public class T { public static void main(String[] a) { System.out.println("NEXUS_JAVA_OK"); } }
            NEXUS_JAVA_SMOKE
            if test -x ${'$'}JAVA_HOME/bin/javac && /usr/local/bin/box64 ${'$'}JAVA_HOME/bin/javac /tmp/T.java; then
                /usr/local/bin/box64 ${'$'}JAVA_HOME/bin/java -cp /tmp T | tee /tmp/nexus-java-smoke.log
                grep -q NEXUS_JAVA_OK /tmp/nexus-java-smoke.log
                echo NEXUS_JAVA_COMPILE_SMOKE_OK
            else
                echo NEXUS_JAVA_JAVAC_NOT_INSTALLED
            fi
            echo NEXUS_JAVA_INSTALL_COMPLETE
        """.trimIndent()

        progress("Подготавливаю x86_64 Java 17 в Debian...")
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

        val output = StringBuilder()
        val reader = Thread {
            process.inputStream.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    synchronized(output) {
                        output.appendLine(line)
                        if (output.length > 50000) output.delete(0, output.length - 40000)
                    }
                    if (ShortLog.isImportant(line)) progress(ShortLog.compact(line, 1, 180))
                }
            }
        }.apply { isDaemon = true; start() }

        if (!process.waitFor(45, TimeUnit.MINUTES)) {
            process.destroyForcibly()
            reader.join(1500)
            error("Установка Java превысила лимит 45 минут.\n" + output.toString())
        }
        reader.join(2000)
        val log = synchronized(output) { output.toString() }
        val javaOk = process.exitValue() == 0 &&
            log.contains("NEXUS_JAVA_X86_64_INSTALLED") &&
            log.contains("NEXUS_JAVA_BOX64_OK") &&
            Regex("(?i)openjdk version").containsMatchIn(log)
        Result(javaOk, buildString {
            appendLine("Гостевая ОС: Debian Bookworm ARM64")
            appendLine("Java runtime: OpenJDK 17 amd64")
            appendLine("Установка пакета: " + if (log.contains("NEXUS_JAVA_X86_64_INSTALLED")) "ПРОЙДЕНА" else "НЕ ЗАВЕРШЕНА")
            appendLine("Box64 запуск Java: " + if (log.contains("NEXUS_JAVA_BOX64_OK")) "ПРОЙДЕН" else "НЕ ПОДТВЕРЖДЁН")
            appendLine("PRoot exit code: " + process.exitValue())
            appendLine()
            append(ShortLog.compact(log, 32, 3200))
            if (javaOk) appendLine("\nJava x86_64 запускается через Box64. Совместимость с VimeWorld ещё не проверена.")
        })
    }.getOrElse { Result(false, "Ошибка установки Java: " + (it.message ?: it.javaClass.simpleName)) }
}

