package com.nexus.vime

import android.content.Context
import android.os.StatFs
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean
import org.tukaani.xz.XZInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream

object DebianRootfsProvisioner {
    const val URL_ROOTFS = "https://github.com/termux/proot-distro/releases/download/v4.17.3/debian-bookworm-aarch64-pd-v4.17.3.tar.xz"
    const val SHA256 = "3a841a794ae5999b33e33b329582ed0379d4f54ca62c6ce5a8eb9cff5ef8900b"
    private const val SIZE = 42912980L
    private const val MAX_EXPANDED = 1500L * 1024 * 1024
    private const val MAX_ENTRIES = 250000
    private val ROOTFS_TOP_LEVEL = setOf("bin", "boot", "dev", "etc", "home", "lib", "lib32", "lib64", "media", "mnt", "opt", "proc", "root", "run", "sbin", "srv", "sys", "tmp", "usr", "var")

    fun rootfs(context: Context) = File(context.filesDir, "linux/debian-bookworm-arm64/rootfs")

    fun installed(context: Context): Boolean {
        val root = rootfs(context)
        return File(root, "etc/os-release").isFile && File(root, "bin/sh").exists() && File(root, "usr").isDirectory
    }

    data class InstallResult(val ok: Boolean, val message: String)

    fun install(context: Context, cancelled: AtomicBoolean = AtomicBoolean(false), progress: (String) -> Unit = {}): InstallResult {
        val base = rootfs(context).parentFile!!
        val archive = File(base, "debian-bookworm-aarch64.tar.xz")
        val staging = File(base, "rootfs.staging")
        val target = rootfs(context)
        try {
            base.mkdirs()
            val free = StatFs(context.filesDir.absolutePath).availableBytes
            require(free >= 1800L * 1024 * 1024) { "Нужно 1,8 ГБ свободного места. Доступно " + (free / 1048576) + " МБ." }
            if (installed(context)) return InstallResult(true, "Debian Bookworm ARM64 уже установлен.")
            staging.deleteRecursively()
            if (!archive.isFile || archive.length() != SIZE || sha256(archive) != SHA256) {
                archive.delete()
                download(archive, cancelled) { n -> progress("Загрузка Debian: " + (n * 100 / SIZE) + "%") }
            }
            require(archive.length() == SIZE && sha256(archive) == SHA256) { "SHA-256 Debian rootfs не совпал." }
            if (cancelled.get()) error("Установка отменена.")
            check(staging.mkdirs()) { "Не удалось создать временный каталог." }
            progress("Распаковка Debian Bookworm ARM64...")
            XZInputStream(BufferedInputStream(FileInputStream(archive))).use { xz ->
                extractTar(BufferedInputStream(xz), staging, cancelled, progress)
            }
            require(File(staging, "etc/os-release").isFile && File(staging, "bin/sh").exists() && File(staging, "usr").isDirectory) {
                "Архив распакован, но маркеры Debian не найдены. " +
                    "etc/os-release=${File(staging, "etc/os-release").exists()}, " +
                    "bin/sh=${File(staging, "bin/sh").exists()}, " +
                    "usr=${File(staging, "usr").isDirectory}. " +
                    "Проверьте структуру rootfs-архива."
            }
            File(staging, "etc/resolv.conf").writeText("nameserver 1.1.1.1\nnameserver 8.8.8.8\n")
            File(staging, "etc/hosts").writeText("127.0.0.1 localhost\n::1 localhost\n")
            if (target.exists()) target.deleteRecursively()
            check(staging.renameTo(target)) { "Не удалось активировать Debian rootfs." }
            progress("Debian установлен.")
            return InstallResult(true, "Debian Bookworm ARM64 установлен. Архив проверен SHA-256.")
        } catch (t: Throwable) {
            staging.deleteRecursively()
            return InstallResult(false, t.message ?: t.javaClass.simpleName)
        } finally {
            archive.delete()
        }
    }

    private fun download(file: File, cancelled: AtomicBoolean, progress: (Long) -> Unit) {
        val part = File(file.parentFile, file.name + ".part")
        part.delete()
        val c = URL(URL_ROOTFS).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 20000; c.readTimeout = 30000; c.instanceFollowRedirects = true
            c.setRequestProperty("User-Agent", "NEXUS-Vime-Launcher")
            c.connect()
            require(c.responseCode in 200..299) { "HTTP " + c.responseCode + " при загрузке Debian." }
            require(c.contentLengthLong < 0 || c.contentLengthLong == SIZE) { "Неожиданный размер rootfs." }
            c.inputStream.use { input ->
                FileOutputStream(part).use { output ->
                    val b = ByteArray(65536); var total = 0L
                    while (true) {
                        if (cancelled.get()) error("Загрузка отменена.")
                        val n = input.read(b); if (n < 0) break
                        total += n; require(total <= SIZE) { "Архив превышает ожидаемый размер." }
                        output.write(b, 0, n); progress(total)
                    }
                    output.fd.sync()
                    require(total == SIZE) { "Загрузка неполная: " + total + " байт." }
                }
            }
            promoteDownloadedArchive(part, file)
        } finally { c.disconnect(); part.delete() }
    }

    /**
     * Android filesystems and OEM storage layers can reject File.renameTo()
     * even when source and destination are in the same directory. Prefer NIO
     * move, then fall back to a verified copy so a completed download is not
     * discarded merely because rename is unsupported.
     */
    internal fun promoteDownloadedArchive(part: File, destination: File) {
        require(part.isFile && part.length() == SIZE) {
            "Временный rootfs-архив неполный: ${part.length()} из $SIZE байт."
        }
        destination.parentFile?.let { parent ->
            if (!parent.exists()) check(parent.mkdirs() || parent.isDirectory) {
                "Не удалось создать каталог для rootfs-архива: ${parent.absolutePath}"
            }
        }
        try {
            java.nio.file.Files.move(
                part.toPath(),
                destination.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: Throwable) {
            try {
                java.nio.file.Files.move(
                    part.toPath(),
                    destination.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING
                )
            } catch (moveError: Throwable) {
                try {
                    FileInputStream(part).use { input ->
                        FileOutputStream(destination, false).use { output ->
                            val buffer = ByteArray(65536)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count)
                            }
                            output.fd.sync()
                        }
                    }
                    require(destination.length() == SIZE) {
                        "Копирование rootfs-архива завершилось с неверным размером: ${destination.length()} из $SIZE байт."
                    }
                    check(part.delete()) { "Архив скопирован, но не удалось удалить временный файл." }
                } catch (copyError: Throwable) {
                    destination.delete()
                    throw IOException(
                        "Не удалось сохранить rootfs-архив. move=${moveError.message}; copy=${copyError.message}",
                        copyError
                    )
                }
            }
        }
        require(destination.isFile && destination.length() == SIZE) {
            "Сохранённый rootfs-архив повреждён: ${destination.length()} из $SIZE байт."
        }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val b = ByteArray(65536)
            while (true) { val n = input.read(b); if (n < 0) break; md.update(b, 0, n) }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    internal fun extractTar(input: InputStream, dest: File, cancelled: AtomicBoolean, progress: (String) -> Unit = {}) {
        val root = dest.canonicalFile
        val buffer = ByteArray(65536)
        var entries = 0
        var expanded = 0L
        TarArchiveInputStream(input).use { tar ->
            while (true) {
                if (cancelled.get()) error("Распаковка отменена.")
                val entry = tar.nextTarEntry ?: break
                entries++
                require(entries <= MAX_ENTRIES) { "Слишком много файлов в rootfs." }
                val path = rootfsRelativePath(entry.name)
                val size = entry.size
                require(size >= 0 && size <= MAX_EXPANDED) { "Некорректный размер TAR." }
                if (path.isEmpty()) continue
                val out = safeFile(root, path)
                when {
                    entry.isDirectory -> {
                        safeParents(root, out.parentFile)
                        if (!out.exists()) check(out.mkdirs()) { "Не удалось создать каталог rootfs: $path" }
                        require(out.isDirectory && !FilesCompat.isLink(out)) { "Небезопасный каталог rootfs: $path" }
                    }
                    entry.isSymbolicLink -> {
                        safeParents(root, out.parentFile)
                        out.parentFile?.mkdirs()
                        if (out.exists() || FilesCompat.isLink(out)) out.delete()
                        val link = entry.linkName
                        require(link.isNotEmpty()) { "Пустая цель symlink: $path" }
                        java.nio.file.Files.createSymbolicLink(out.toPath(), java.nio.file.Paths.get(link))
                    }
                    entry.isLink -> {
                        val linkPath = rootfsRelativePath(entry.linkName)
                        require(linkPath.isNotEmpty()) { "Пустая цель hardlink: $path" }
                        val source = safeFile(root, linkPath)
                        safeParents(root, out.parentFile)
                        require(source.isFile && !FilesCompat.isLink(source)) { "Не найден безопасный hardlink ${entry.linkName}" }
                        out.parentFile?.mkdirs()
                        java.nio.file.Files.copy(source.toPath(), out.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                    }
                    else -> {
                        require(tar.canReadEntryData(entry)) { "Неподдерживаемый тип TAR: $path" }
                        safeParents(root, out.parentFile)
                        require(!FilesCompat.isLink(out)) { "Попытка записи поверх symlink из rootfs-архива: $path" }
                        require(!out.isDirectory) { "Ожидался файл, но найден каталог: $path" }
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { output ->
                            var left = size
                            while (left > 0) {
                                if (cancelled.get()) error("Распаковка отменена.")
                                val count = tar.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
                                if (count < 0) error("Обрезанный TAR-файл: $path")
                                output.write(buffer, 0, count)
                                left -= count
                            }
                        }
                        val mode = entry.mode.toLong()
                        out.setReadable((mode and 292L) != 0L, false)
                        out.setWritable((mode and 146L) != 0L, false)
                        out.setExecutable((mode and 73L) != 0L, false)
                        expanded += size
                        require(expanded <= MAX_EXPANDED) { "Rootfs превысил лимит 1,5 ГБ." }
                    }
                }
                if (entries % 500 == 0) {
                    progress("Распаковано записей: $entries, объём: ${expanded / 1048576} МБ")
                }
            }
        }
    }

    /**
     * Rootfs tarballs are not always rooted at the archive's first path
     * component. Some producers wrap the filesystem in one or more directory
     * names (for example rootfs/etc/os-release). Find the first canonical
     * Linux root directory and discard only components before it. This keeps
     * ordinary ./etc/... archives unchanged while avoiding an extra wrapper
     * directory that makes the installed guest look empty.
     */
    internal fun rootfsRelativePath(value: String): String {
        val normalized = normalizeTarPath(value)
        if (normalized.isEmpty()) return ""
        val parts = normalized.split('/')
        val rootIndex = parts.indexOfFirst { it in ROOTFS_TOP_LEVEL }
        return if (rootIndex >= 0) parts.drop(rootIndex).joinToString("/") else normalized
    }

    /**
     * Normalizes paths from USTAR, PAX and GNU TAR entries without removing
     * the first path component. Rootfs archives commonly store entries as
     * ./etc/... and dropping that component would silently flatten Debian.
     */
    internal fun normalizeTarPath(value: String): String {
        val normalized = value.replace('\\', '/')
        require(!normalized.startsWith("/") && !normalized.startsWith("\\")) {
            "Обнаружен абсолютный путь TAR."
        }
        val parts = normalized.split('/')
            .filter { it.isNotEmpty() && it != "." }
        require(parts.none { it == ".." }) { "Обнаружен небезопасный путь TAR." }
        return parts.joinToString("/")
    }

    private fun safeFile(root: File, path: String): File {
        require(!path.startsWith("/") && path.split('/').none { it == ".." || it.isEmpty() }) { "Небезопасный путь rootfs." }
        val f = File(root, path)
        val parent = f.parentFile.canonicalFile
        require(parent.path == root.path || parent.path.startsWith(root.path + File.separator)) { "Выход за пределы rootfs." }
        return f
    }

    private fun safeParents(root: File, parent: File?) {
        if (parent == null) return
        val rel = root.toPath().relativize(parent.absoluteFile.toPath().normalize())
        var cur = root
        for (part in rel) {
            cur = File(cur, part.toString())
            require(!FilesCompat.isLink(cur)) { "Попытка записи через symlink в архиве." }
            if (!cur.exists()) cur.mkdir()
            require(cur.isDirectory) { "Небезопасный родительский каталог." }
        }
    }

    private object FilesCompat {
        fun isLink(file: File) = runCatching { java.nio.file.Files.isSymbolicLink(file.toPath()) }.getOrDefault(false)
    }
}

