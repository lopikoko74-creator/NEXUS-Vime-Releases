package com.nexus.vime

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

internal object LauncherUpdater {
    // The unauthenticated GitHub API is rate-limited per shared public IP.
    // Resolve /releases/latest through GitHub's normal redirect instead.
    private const val LATEST_RELEASE_PAGE =
        "https://github.com/lopikoko74-creator/NEXUS-Vime-Releases/releases/latest"
    private const val APK_ASSET = "nexus-vime-launcher.apk"
    private const val CHECKSUM_ASSET = "$APK_ASSET.sha256"
    private const val EXPECTED_PACKAGE = "com.nexus.vime"
    private const val MAX_APK_BYTES = 250L * 1024L * 1024L
    private const val MAX_CHECKSUM_BYTES = 4096L

    data class DownloadedUpdate(val version: String, val file: File)

    fun downloadLatest(context: Context, onProgress: (String) -> Unit): DownloadedUpdate? {
        val releaseConnection = (URL(LATEST_RELEASE_PAGE).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            requestMethod = "GET"
            setRequestProperty("User-Agent", "NEXUS-Vime-Launcher")
            setRequestProperty("Accept", "text/html")
        }
        val tag = try {
            val code = releaseConnection.responseCode
            if (code !in 200..299) error("GitHub вернул HTTP $code при проверке обновлений. Попробуй позже.")
            val finalUrl = releaseConnection.url
            val prefix = "/lopikoko74-creator/NEXUS-Vime-Releases/releases/tag/"
            require(finalUrl.host.equals("github.com", ignoreCase = true) && finalUrl.path.startsWith(prefix)) {
                "GitHub не перенаправил на страницу последнего опубликованного релиза."
            }
            finalUrl.path.removePrefix(prefix).substringBefore('/').removePrefix("v")
        } finally { releaseConnection.disconnect() }

        require(tag.isNotBlank()) { "GitHub Release не содержит номер версии." }
        if (compareVersions(tag, BuildConfig.VERSION_NAME) <= 0) return null

        // Release asset URLs are deterministic; this avoids the rate-limited
        // unauthenticated GitHub Releases API while retaining SHA-256 verification.
        val releaseBase = "https://github.com/lopikoko74-creator/NEXUS-Vime-Releases/releases/download/v$tag/"
        val assetUrl = requireHttpsGithubUrl(releaseBase + APK_ASSET)
        val checksumAssetUrl = requireHttpsGithubUrl(releaseBase + CHECKSUM_ASSET)

        onProgress("Найдена версия $tag. Проверяю контрольную сумму...")
        val checksumText = downloadSmallText(checksumAssetUrl)
        val expectedChecksum = checksumText.trim().split(Regex("\\s+"), limit = 2).first()
        require(expectedChecksum.matches(Regex("[0-9a-fA-F]{64}"))) { "Файл контрольной суммы имеет неверный формат." }
        onProgress("Контрольная сумма получена. Скачиваю APK...")
        val target = File(context.cacheDir, APK_ASSET)
        downloadApk(assetUrl, target, onProgress)
        try {
            val actualDigest = sha256(target)
            require(actualDigest.equals(expectedChecksum, ignoreCase = true)) {
                "SHA-256 APK не совпал с опубликованной контрольной суммой. Установка отменена."
            }
            verifyPackage(context, target, tag)
        } catch (error: Throwable) {
            target.delete()
            throw error
        }
        return DownloadedUpdate(tag, target)
    }

    private fun requireHttpsGithubUrl(value: String): String {
        val url = URL(value)
        require(url.protocol.equals("https", ignoreCase = true)) { "GitHub предоставил небезопасную ссылку загрузки." }
        require(url.host.equals("github.com", ignoreCase = true)) { "Ссылка загрузки должна вести на github.com." }
        return value
    }

    private fun downloadSmallText(url: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000; readTimeout = 20_000; instanceFollowRedirects = true
            setRequestProperty("User-Agent", "NEXUS-Vime-Launcher")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) error("Не удалось скачать SHA-256: HTTP $code.")
            val length = connection.contentLengthLong
            require(length in 1L..MAX_CHECKSUM_BYTES) { "Файл SHA-256 имеет недопустимый размер." }
            return connection.inputStream.use { input ->
                val output = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(512)
                var total = 0L
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    require(total <= MAX_CHECKSUM_BYTES) { "Файл SHA-256 слишком большой." }
                    output.write(buffer, 0, count)
                }
                require(total > 0L) { "Файл SHA-256 пустой." }
                output.toString("UTF-8")
            }
        } finally { connection.disconnect() }
    }

    private fun downloadApk(url: String, target: File, onProgress: (String) -> Unit) {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000; readTimeout = 60_000; instanceFollowRedirects = true
            setRequestProperty("User-Agent", "NEXUS-Vime-Launcher")
            setRequestProperty("Accept", "application/octet-stream")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) error("Не удалось скачать APK: HTTP $code.")
            val announcedLength = connection.contentLengthLong
            require(announcedLength in 1L..MAX_APK_BYTES) { "APK имеет недопустимый размер." }
            connection.inputStream.use { input ->
                target.outputStream().buffered().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        require(total <= MAX_APK_BYTES) { "Загрузка остановлена: APK слишком большой." }
                        output.write(buffer, 0, count)
                        val percent = (total * 100 / announcedLength).toInt().coerceIn(0, 100)
                        onProgress("Скачивание обновления: $percent%")
                    }
                    require(total == announcedLength) { "APK скачан не полностью: $total из $announcedLength байт." }
                }
            }
        } catch (error: Throwable) { target.delete(); throw error }
        finally { connection.disconnect() }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    @Suppress("DEPRECATION")
    private fun verifyPackage(context: Context, apk: File, expectedVersion: String) {
        val info = context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)
            ?: error("Скачанный файл не является корректным APK.")
        require(info.packageName == EXPECTED_PACKAGE) { "APK принадлежит другому приложению (${info.packageName}). Установка отменена." }
        require(info.versionName?.removePrefix("v") == expectedVersion) { "Версия внутри APK не совпадает с тегом GitHub Release." }
        require(info.versionCode > BuildConfig.VERSION_CODE) { "APK имеет устаревший или неподходящий versionCode." }
    }

    fun launchInstaller(context: Context, apk: File) {
        val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    internal fun compareVersions(left: String, right: String): Int {
        fun parse(value: String): Pair<List<Long>, List<String>?> {
            val withoutBuild = value.substringBefore('+')
            val parts = withoutBuild.split('-', limit = 2)
            val core = parts[0].split('.').map { it.toLongOrNull() ?: 0L }
            val preRelease = parts.getOrNull(1)?.split('.')
            return core to preRelease
        }
        val (leftCore, leftPre) = parse(left)
        val (rightCore, rightPre) = parse(right)
        for (index in 0 until maxOf(leftCore.size, rightCore.size)) {
            val difference = (leftCore.getOrElse(index) { 0L }).compareTo(rightCore.getOrElse(index) { 0L })
            if (difference != 0) return difference
        }
        if (leftPre == null && rightPre == null) return 0
        if (leftPre == null) return 1
        if (rightPre == null) return -1
        for (index in 0 until maxOf(leftPre.size, rightPre.size)) {
            val a = leftPre.getOrNull(index) ?: return -1
            val b = rightPre.getOrNull(index) ?: return 1
            val aNumber = a.toLongOrNull()
            val bNumber = b.toLongOrNull()
            val difference = when {
                aNumber != null && bNumber != null -> aNumber.compareTo(bNumber)
                aNumber != null -> -1
                bNumber != null -> 1
                else -> a.compareTo(b)
            }
            if (difference != 0) return difference
        }
        return 0
    }
}

