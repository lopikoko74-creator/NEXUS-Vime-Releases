package com.nexus.vime

import android.app.Activity
import android.app.ActivityManager
import android.app.AlertDialog
import android.os.Build
import android.os.Bundle
import android.net.Uri
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.FrameLayout
import android.view.View
import android.widget.*
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowInsetsController
import java.util.Locale

class MainActivity : Activity() {
    companion object {
        private const val REQUEST_DEB = 7104
    }
    private lateinit var status: TextView
    private var operationOverlay: FrameLayout? = null
    private var operationLabel: TextView? = null
    private var operationProgress: ProgressBar? = null
    private var selectedDebFile: java.io.File? = null
    private var playSetupRunning = false
    private var pendingPlayAfterDebSelection = false
    private val launchLogFile by lazy { java.io.File(filesDir, "nexus-launch.log") }
    private val diagnosticEvidenceFile by lazy { java.io.File(filesDir, "nexus-diagnostic-evidence.txt") }
    private val diagnosticSnapshotFile by lazy { java.io.File(filesDir, "nexus-diagnostic.txt") }

    private fun recentLogText(raw: String, maxLines: Int = 24, maxChars: Int = 3200): String {
        val joined = raw.lineSequence().toList().takeLast(maxLines).joinToString("\n")
        return if (joined.length <= maxChars) joined else "…\n" + joined.takeLast(maxChars)
    }

    // Keep the report header and its newest evidence. Truncating only the
    // beginning used to discard the final process/Box64 findings.
    private fun limitUtf8(text: String, maxBytes: Int): String {
        if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return text
        val marker = "\n[... MIDDLE OMITTED TO FIT 8 KB ...]\n"
        val headBudget = maxBytes / 3
        val tailBudget = maxBytes - headBudget - marker.toByteArray(Charsets.UTF_8).size

        fun prefixWithinBytes(value: String, budget: Int): String {
            var end = 0
            var used = 0
            while (end < value.length) {
                val cp = value.codePointAt(end)
                val count = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8).size
                if (used + count > budget) break
                used += count
                end += Character.charCount(cp)
            }
            return value.substring(0, end)
        }

        fun suffixWithinBytes(value: String, budget: Int): String {
            var start = value.length
            var used = 0
            while (start > 0) {
                val cp = value.codePointBefore(start)
                val count = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8).size
                if (used + count > budget) break
                used += count
                start -= Character.charCount(cp)
            }
            return value.substring(start)
        }

        return prefixWithinBytes(text, headBudget).trimEnd() + marker +
            suffixWithinBytes(text, tailBudget).trimStart()
    }

    @Synchronized private fun appendLaunchLog(message: String) {
        runCatching {
            launchLogFile.appendText("[${java.text.SimpleDateFormat("HH:mm:ss", Locale.US).format(java.util.Date())}] ${ShortLog.compact(message, 8, 900)}\n")
            if (launchLogFile.length() > 12_000L) {
                launchLogFile.writeText(recentLogText(launchLogFile.readText(), 70, 9_000))
            }
        }
    }

    private fun installCrashLogger() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            appendLaunchLog("FATAL CRASH on ${thread.name}: ${error.javaClass.name}: ${error.message}")
            runCatching {
                launchLogFile.appendText(ShortLog.compact(android.util.Log.getStackTraceString(error), 10, 1200) + "\n")
            }
            runCatching {
                val process = ProcessBuilder("logcat", "-d", "-t", "250")
                    .redirectErrorStream(true).start()
                val tail = process.inputStream.bufferedReader().use { it.readText() }
                process.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
                launchLogFile.appendText("\n--- LOGCAT ---\n" + ShortLog.compact(tail, 12, 1600))
            }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun copyVimeDiagnostics() {
        val raw = if (diagnosticEvidenceFile.isFile) runCatching { diagnosticEvidenceFile.readText() }.getOrDefault("") else ""
        val runtime = VimeWorldLauncher.logs()
        val source = listOf(raw, runtime).filter { it.isNotBlank() }.joinToString("\n\n")
        val lines = source.lineSequence().toList()
        val markers = listOf(
            "NEXUS_VIME_X11_WINDOW_TREE_BEGIN" to 10,
            "NEXUS_VIME_PROCESS_TREE_BEGIN" to 32,
            "NEXUS_VIME_TIMELINE_BEGIN" to 55,
            "NEXUS_VIME_WEBKIT_SANDBOX_DIAGNOSTICS_BEGIN" to 12,
            "NEXUS_VIME_MAIN_PROCESS_STATUS_BEGIN" to 10,
            "NEXUS_VIME_RUNTIME_STATE_BEGIN" to 42,
            "NEXUS_VIME_WEBKIT_LOGS_BEGIN" to 12,
            "NEXUS_VIME_PROCESS_FORENSICS_BEGIN" to 28,
            "NEXUS_VIME_BOX64_FAILURES_BEGIN" to 22,
            "NEXUS_VIME_BOX64_LOG_BEGIN" to 18,
            "NEXUS_VIME_OFFICIAL_ENTRYPOINT_BEGIN" to 20
        )
        val selected = linkedSetOf<String>()
        for ((marker, limit) in markers) {
            val start = lines.indexOfLast { marker in it }
            if (start < 0) continue
            val endMarker = marker.replace("_BEGIN", "_END")
            val end = (start + 1 until lines.size).firstOrNull { endMarker in lines[it] } ?: continue
            lines.subList(start, (end + 1).coerceAtMost(start + limit + 2)).forEach { selected.add(it.take(280)) }
        }
        lines.filter { line ->
            line.startsWith("NEXUS_") || listOf(
                "window_missing", "window_ready", "entry=", "gtk_mode=",
                "error", "failed", "fatal", "exception", "signal", "abort",
                "exit code", "not found", "permission denied", "connection refused"
            ).any { it in line.lowercase(Locale.ROOT) }
        }.takeLast(70).forEach { selected.add(it.take(280)) }

        val memory = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        memory.getMemoryInfo(mi)
        val deb = selectedDebFile?.takeIf { it.isFile }
        val digest = deb?.let { file ->
            runCatching {
                val md = java.security.MessageDigest.getInstance("SHA-256")
                file.inputStream().use { input ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) { val n = input.read(buffer); if (n <= 0) break; md.update(buffer, 0, n) }
                }
                md.digest().joinToString("") { "%02x".format(it) }
            }.getOrDefault("не удалось вычислить")
        } ?: "DEB не выбран"
        val launchTail = if (launchLogFile.isFile) runCatching { launchLogFile.readLines().takeLast(18) }.getOrDefault(emptyList()) else emptyList()
        val report = buildString {
            appendLine("NEXUS VIME · TARGETED DIAGNOSTIC")
            appendLine("Time: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(java.util.Date())}")
            appendLine("Launcher: ${BuildConfig.VERSION_NAME}")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}; Android ${Build.VERSION.RELEASE}; API ${Build.VERSION.SDK_INT}")
            appendLine("ABI: ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("RAM: ${mi.availMem / 1048576} MB free / ${mi.totalMem / 1048576} MB total")
            appendLine("DEB: ${deb?.name ?: "none"}; bytes=${deb?.length() ?: 0}; sha256=$digest")
            appendLine("Debian installed: ${runCatching { DebianRootfsProvisioner.installed(this@MainActivity) }.getOrDefault(false)}")
            appendLine()
            appendLine("=== LAUNCHER LAST EVENTS ===")
            launchTail.forEach { appendLine(it.take(260)) }
            appendLine()
            appendLine("=== TARGETED LINUX / X11 / WEBKIT / BOX64 EVIDENCE ===")
            if (selected.isEmpty()) {
                appendLine("No runtime evidence found. Press PLAY once, wait for the failure or window, then press this button again.")
                appendLine("Saved diagnostic exists: ${diagnosticEvidenceFile.isFile}; bytes=${diagnosticEvidenceFile.length()}")
            } else selected.forEach { appendLine(it) }
            appendLine()
            appendLine("=== END ===")
        }.let { limitUtf8(it, 8_000) }
        runCatching { diagnosticSnapshotFile.writeText(report) }
        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("NEXUS Vime targeted diagnostic", report))
        Toast.makeText(this, "Диагностика скопирована: ${report.length} символов", Toast.LENGTH_LONG).show()
    }
    private fun showLaunchLogs() {
        val content = if (launchLogFile.isFile) recentLogText(launchLogFile.readText(), 28, 3600) else "Журнал пока пуст. Нажми «Играть», чтобы записать этапы запуска."
        val view = TextView(this).apply {
            text = content
            textSize = 12f
            setTextColor(Color.WHITE)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply { addView(view, ViewGroup.LayoutParams(-1, -2)) }
        AlertDialog.Builder(this).setTitle("Журнал запуска")
            .setView(scroll)
            .setNeutralButton("КОПИРОВАТЬ") { _, _ ->
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("NEXUS launch log", content))
                Toast.makeText(this, "Журнал скопирован", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("ЗАКРЫТЬ", null).show()
    }

    /** Hide Android status/navigation bars; a deliberate edge swipe reveals them temporarily. */
    private fun applyImmersiveMode() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.let { controller ->
                controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                controller.systemBarsBehavior =
                    WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersiveMode()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun showOperation(message: String) {
        runOnUiThread {
            val decor = window.decorView as ViewGroup
            var overlay = operationOverlay
            if (overlay == null) {
                val card = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(16), dp(12), dp(16), dp(12))
                    background = GradientDrawable().apply {
                        setColor(Color.rgb(20, 31, 47))
                        cornerRadius = dp(16).toFloat()
                        setStroke(dp(1), Color.rgb(57, 91, 126))
                    }
                    elevation = dp(20).toFloat()
                }
                operationLabel = TextView(this).apply {
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
                    maxLines = 3
                }
                card.addView(operationLabel, LinearLayout.LayoutParams(-1, -2))
                operationProgress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                    isIndeterminate = true
                    max = 100
                    progress = 0
                    indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.rgb(83, 190, 255))
                    progressTintList = android.content.res.ColorStateList.valueOf(Color.rgb(83, 190, 255))
                }
                card.addView(operationProgress, LinearLayout.LayoutParams(-1, dp(6)).apply {
                    topMargin = dp(10)
                })
                overlay = FrameLayout(this).apply {
                    setPadding(dp(12), dp(8), dp(12), 0)
                    addView(card, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
                    isClickable = false
                    isFocusable = false
                }
                operationOverlay = overlay
                decor.addView(overlay, ViewGroup.LayoutParams(-1, -2))
            }
            updateOperationUi(message)
            overlay.visibility = View.VISIBLE
            overlay.bringToFront()
        }
    }

    private fun updateOperationUi(message: String) {
        operationLabel?.text = message
        val percent = if ("%" in message) message.substringBefore("%").takeLastWhile { it.isDigit() }.toIntOrNull() else null
        operationProgress?.apply {
            if (percent != null) {
                isIndeterminate = false
                progress = percent.coerceIn(0, 100)
            } else {
                isIndeterminate = true
            }
        }
        operationOverlay?.bringToFront()
    }

    private fun updateOperation(message: String) {
        runOnUiThread { updateOperationUi(message) }
    }

    private fun finishOperation(message: String) {
        runOnUiThread {
            operationOverlay?.visibility = View.GONE
            status.text = message
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        installCrashLogger()
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        window.statusBarColor = Color.rgb(9, 13, 21)
        window.navigationBarColor = Color.rgb(9, 13, 21)
        applyImmersiveMode()

        val ui = LauncherUi(
            activity = this,
            onPlay = { startPlayFlow() },
            onSettings = { },
            onUpdate = { checkForLauncherUpdate() },
            onChooseDeb = { openDebPicker() },
            onDiagnostics = { showDeviceDiagnostics() },
            onProotTest = { runProotSmokeTest() },
            onReadiness = { showRuntimeReadiness() },
            onInstallDebian = { installDebianRootfs() },
            onDebianTest = { testDebianGuest() },
            onBox64 = { installBox64() },
            onJava = { installJavaRuntime() },
            onDisplay = { openLinuxDisplay() },
            onAbout = { showAbout() },
            onLogs = { showLaunchLogs() },
            onCopyDiagnostics = { copyVimeDiagnostics() }
        )
        status = ui.statusView
        selectedDebFile = java.io.File(filesDir, "vimeworld-selected.deb").takeIf { it.isFile && it.length() > 0L }
        setContentView(ui.create())
    }

    private fun startPlayFlow() {
        if (playSetupRunning) {
            Toast.makeText(this, "Подготовка уже выполняется", Toast.LENGTH_SHORT).show()
            return
        }
        val deb = selectedDebFile?.takeIf { it.isFile && it.length() > 0L }
        if (deb == null) {
            pendingPlayAfterDebSelection = true
            AlertDialog.Builder(this)
                .setTitle("Нужен VimeWorld DEB")
                .setMessage("Выбери установочный пакет VimeWorld для Linux amd64. После выбора лаунчер продолжит подготовку автоматически.")
                .setPositiveButton("ВЫБРАТЬ ФАЙЛ") { _, _ -> openDebPicker() }
                .setNegativeButton("ОТМЕНА") { _, _ -> pendingPlayAfterDebSelection = false }
                .show()
            return
        }
        playSetupRunning = true
        launchLogFile.writeText("NEXUS VIME LAUNCH SESSION\nAndroid ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT}, ABI ${Build.SUPPORTED_ABIS.joinToString()}\n")
        appendLaunchLog("Нажата кнопка ИГРАТЬ; DEB=${deb.name}, размер=${deb.length()} bytes")
        showOperation("Проверяю устройство и готовлю запуск VimeWorld...")
        Thread {
            val report = StringBuilder()
            fun step(name: String, action: () -> Pair<Boolean, String>): Boolean {
                appendLaunchLog("НАЧАЛО ЭТАПА: $name")
                updateOperation(name)
                val result = action()
                val isLaunchStage = name.contains("ЭТАП 9/9")
                if (isLaunchStage) {
                    val rawRuntime = VimeWorldLauncher.logs()
                    val diagnostic = buildString {
                        appendLine("NEXUS VIME TARGETED EVIDENCE")
                        appendLine("Timestamp: ${java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(java.util.Date())}")
                        appendLine("Android: ${Build.MODEL} / ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}")
                        appendLine("DEB: ${deb.name} (${deb.length()} bytes)")
                        appendLine("Runtime output captured: ${rawRuntime.length} characters")
                        appendLine()
                        appendLine("--- FILTERED X11 / PROCESS / WEBKIT / BOX64 EVIDENCE ---")
                        appendLine(rawRuntime.ifBlank { "Runtime evidence is empty; launch failed before Box64 start." }.takeLast(12_000))
                        appendLine("--- LAUNCH RESULT ---")
                        appendLine(result.second)
                    }
                    runCatching { diagnosticEvidenceFile.writeText(diagnostic.takeLast(14_000)) }
                    appendLaunchLog("Технические данные запуска сохранены: ${diagnosticEvidenceFile.length()} bytes")
                }
                // Keep the targeted X11/WebKit/Box64 report from stage 9 intact.
                // Earlier provisioning stages still use short progress snippets.
                val stageReport = if (isLaunchStage) {
                    ShortLog.compact(result.second, 84, 8_500)
                } else {
                    ShortLog.compact(result.second, 8, 900)
                }
                report.appendLine("=== $name ===")
                report.appendLine(stageReport)
                report.appendLine()
                appendLaunchLog("$name\n${if (isLaunchStage) stageReport else ShortLog.compact(result.second, 8, 1000)}")
                return result.first
            }
            var success = false
            var failure = ""
            try {
                val memory = getSystemService(ACTIVITY_SERVICE) as ActivityManager
                val info = ActivityManager.MemoryInfo()
                memory.getMemoryInfo(info)
                if (!Build.SUPPORTED_ABIS.contains("arm64-v8a")) error("Устройство не поддерживает ARM64.")
                val minimumFreeRam = if (info.totalMem <= 5L * 1024L * 1024L * 1024L) {
                    700L * 1024L * 1024L
                } else {
                    900L * 1024L * 1024L
                }
                if (info.availMem < minimumFreeRam) {
                    error("Недостаточно свободной оперативной памяти. Для подготовки нужно хотя бы ${minimumFreeRam / 1048576} МБ свободно.")
                }
                // Space checks belong to the provisioning step that needs them.
                // Requiring 3 GB on every Play press blocked already-installed runtimes.
                if (!step("ЭТАП 1/9 · Проверяю PRoot на Android") {
                    val r = RuntimeSmokeTest.run(this)
                    r.success to r.report
                }) error("PRoot не прошёл проверку.")
                if (!DebianRootfsProvisioner.installed(this)) {
                    if (!step("ЭТАП 2/9 · Устанавливаю Debian ARM64") {
                        val r = DebianRootfsProvisioner.install(this) { updateOperation(it) }
                        r.ok to r.message
                    }) error("Не удалось установить Debian.")
                } else {
                    step("ЭТАП 2/9 · Проверяю установленный Debian") {
                        true to "Debian rootfs уже существует, повторная загрузка не требуется."
                    }
                }
                if (!step("ЭТАП 3/9 · Проверяю Debian и glibc") {
                    val r = DebianGuestRunner.smokeTest(this)
                    r.ok to r.report
                }) error("Debian / glibc не прошёл проверку.")
                if (!step("ЭТАП 4/9 · Устанавливаю или проверяю Box64") {
                    val r = Box64Provisioner.installAndTest(this) { updateOperation("Box64: $it") }
                    r.ok to r.report
                }) error("Box64 не прошёл x86_64 smoke test.")
                if (!step("ЭТАП 5/9 · Устанавливаю и проверяю Java 17 amd64") {
                    val r = JavaRuntimeProvisioner.installAndTest(this) { updateOperation("Java: $it") }
                    r.ok to r.report
                }) error("Java не запускается через Box64.")
                if (!step("ЭТАП 6/9 · Распаковываю и проверяю VimeWorld DEB") {
                    val r = DebGuestInstaller.extractAndAudit(this, deb) { updateOperation("VimeWorld: $it") }
                    r.ok to r.report
                }) error("Пакет VimeWorld не прошёл проверку или распаковку.")
                if (!step("ЭТАП 7/9 · Подготавливаю Linux-графику") {
                    val r = LinuxDisplayProvisioner.start(this) { updateOperation("Графика: $it") }
                    r.ok to r.report
                }) error("Не удалось подготовить Linux-графику.")
                if (!step("ЭТАП 8/9 · Анализирую точку запуска и зависимости VimeWorld") {
                    val r = VimeWorldRuntimeAudit.run(this, deb)
                    r.ok to r.report
                }) error("Не удалось завершить аудит файлов VimeWorld.")
                if (!step("ЭТАП 9/9 · Устанавливаю официальный пакет и запускаю VimeWorld") {
                    val r = VimeWorldLauncher.start(this, deb) { updateOperation("VimeWorld: $it") }
                    r.started to r.report
                }) error("Процесс VimeWorld не подтвердил запуск. Смотри журнал запуска.")
                success = true
            } catch (t: Throwable) {
                failure = t.message ?: t.javaClass.simpleName
                appendLaunchLog("ИСКЛЮЧЕНИЕ: ${t.javaClass.name}: $failure")
                report.appendLine("ОСТАНОВЛЕНО: $failure")
            }
            appendLaunchLog(if (success) "VimeWorld process confirmed alive for 15 seconds; visible rendering still requires device confirmation." else "Подготовка завершилась ошибкой: $failure")
            val finalReport = recentLogText(report.toString(), 90, 9_000)
            appendLaunchLog("ИТОГ ЗАПУСКА\n$finalReport")
            runOnUiThread {
                playSetupRunning = false
                operationOverlay?.visibility = View.GONE
                if (success) {
                    status.text = "VimeWorld запущен. Проверяю изображение."
                    appendLaunchLog("Открываю встроенный экран Linux-дисплея.")
                    Toast.makeText(this, "VimeWorld запускается", Toast.LENGTH_LONG).show()
                    startActivity(Intent(this, VncDisplayActivity::class.java))
                } else {
                    status.text = "Подготовка остановлена: " + failure
                    AlertDialog.Builder(this)
                        .setTitle("Не удалось запустить VimeWorld")
                        .setMessage(failure + "\n\n" + finalReport)
                        .setNeutralButton("КОПИРОВАТЬ ОТЧЁТ") { _, _ ->
                            val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("NEXUS Play recent report", finalReport))
                            Toast.makeText(this, "Скопированы последние строки отчёта", Toast.LENGTH_SHORT).show()
                        }
                        .setPositiveButton("ЗАКРЫТЬ", null)
                        .show()
                }
            }
        }.start()
    }

    private fun showAbout() {
        AlertDialog.Builder(this)
            .setTitle("NEXUS Vime Launcher")
            .setMessage(
                "Версия: ${BuildConfig.VERSION_NAME}\n" +
                    "Платформа: Android ARM64\n" +
                    "Linux-среда: Debian Bookworm ARM64\n" +
                    "x86_64 runtime: Box64 (установка и проверка отдельно)\n\n" +
                    "Запуск VimeWorld ещё находится в разработке."
            )
            .setPositiveButton("ЗАКРЫТЬ", null)
            .show()
    }

    private fun checkForLauncherUpdate() {
        showOperation("Проверяю обновления на GitHub...")
        Thread {
            val result = runCatching {
                LauncherUpdater.downloadLatest(this) { message -> updateOperation(message) }
            }
            runOnUiThread {
                result.onSuccess { update ->
                    if (update == null) {
                        finishOperation("Установлена последняя версия " + BuildConfig.VERSION_NAME)
                        Toast.makeText(this, "Обновлений нет", Toast.LENGTH_LONG).show()
                    } else {
                        finishOperation("Обновление " + update.version + " скачано. Открываю установщик Android...")
                        runCatching { LauncherUpdater.launchInstaller(this, update.file) }
                            .onSuccess {
                                Toast.makeText(this, "Подтверди установку в системном окне Android", Toast.LENGTH_LONG).show()
                            }
                            .onFailure { error ->
                                AlertDialog.Builder(this)
                                    .setTitle("Не удалось открыть установщик")
                                    .setMessage(error.message ?: "Неизвестная ошибка.")
                                    .setPositiveButton("ЗАКРЫТЬ", null)
                                    .show()
                            }
                    }
                }.onFailure { error ->
                    finishOperation("Проверка обновлений не удалась")
                    AlertDialog.Builder(this)
                        .setTitle("Ошибка обновления")
                        .setMessage(error.message ?: "Не удалось проверить GitHub Releases.")
                        .setPositiveButton("ЗАКРЫТЬ", null)
                        .show()
                }
            }
        }.start()
    }

    private fun openDebPicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                "application/vnd.debian.binary-package",
                "application/x-debian-package",
                "application/octet-stream"
            ))
        }
        startActivityForResult(intent, REQUEST_DEB)
    }

    @Deprecated("Uses the platform document picker for broad Android compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_DEB || resultCode != RESULT_OK) return
        val uri: Uri = data?.data ?: return
        showOperation("Читаю метаданные DEB...")
        Thread {
            val result = runCatching {
                val destination = java.io.File(filesDir, "vimeworld-selected.deb")
                contentResolver.openInputStream(uri)?.use { input ->
                    java.io.FileOutputStream(destination).use { output -> input.copyTo(output) }
                } ?: error("Android не смог открыть выбранный файл.")
                require(destination.isFile && destination.length() > 0L) { "Выбранный DEB пуст." }
                val report = destination.inputStream().use { DebPackageInspector.inspect(it) }
                destination to report
            }
            runOnUiThread {
                result.onSuccess { (file, report) ->
                    selectedDebFile = file
                    finishOperation("DEB сохранён и проверен: ${report.packageName ?: "неизвестный пакет"}")
                    if (pendingPlayAfterDebSelection) {
                        pendingPlayAfterDebSelection = false
                        if (report.architecture == "amd64") startPlayFlow()
                        else showDebReport(report)
                    } else {
                        showDebReport(report)
                    }
                }.onFailure { error ->
                    finishOperation("Не удалось прочитать DEB")
                    AlertDialog.Builder(this)
                        .setTitle("Ошибка анализа DEB")
                        .setMessage(error.message ?: "Неизвестная ошибка.")
                        .setPositiveButton("ЗАКРЫТЬ", null)
                        .show()
                }
            }
        }.start()
    }


    private fun showDebReport(report: DebReport) {
        val content = TextView(this).apply {
            text = report.asText()
            textSize = 15f
            setTextColor(Color.WHITE)
            setPadding(22, 18, 22, 18)
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply {
            addView(content, android.view.ViewGroup.LayoutParams(-1, -2))
            isFillViewport = true
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Результат анализа DEB")
            .setView(scroll)
            .setNeutralButton("КОПИРОВАТЬ ОТЧЁТ") { _, _ ->
                val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("NEXUS DEB report", report.asText()))
                Toast.makeText(this, "Отчёт скопирован", Toast.LENGTH_SHORT).show()
            }
            .setPositiveButton("ЗАКРЫТЬ", null)
            .create()
        dialog.setButton(AlertDialog.BUTTON_NEGATIVE, "РАСПАКОВАТЬ В DEBIAN") { _, _ ->
            val deb = selectedDebFile
            if (deb == null) {
                Toast.makeText(this, "Сначала выбери DEB заново", Toast.LENGTH_LONG).show()
            } else if (report.architecture != "amd64") {
                AlertDialog.Builder(this).setTitle("Нужен пакет amd64")
                    .setMessage("Текущий пакет: ${report.architecture ?: "архитектура не определена"}. Для Box64 требуется Linux x86_64 (amd64).")
                    .setPositiveButton("ЗАКРЫТЬ", null).show()
            } else {
                showOperation("Распаковываю VimeWorld в Debian...")
                Thread {
                    val result = DebGuestInstaller.extractAndAudit(this, deb) { message -> updateOperation(message) }
                    runOnUiThread {
                        finishOperation(if (result.ok) "VimeWorld DEB распакован, аудит завершён" else "Распаковка VimeWorld DEB не удалась")
                        AlertDialog.Builder(this)
                            .setTitle(if (result.ok) "Аудит payload завершён" else "Ошибка распаковки DEB")
                            .setMessage(result.report)
                            .setNeutralButton("КОПИРОВАТЬ ОТЧЁТ") { _, _ ->
                                val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                                clipboard.setPrimaryClip(android.content.ClipData.newPlainText("NEXUS VimeWorld payload audit", result.report))
                            }
                            .setPositiveButton("ЗАКРЫТЬ", null)
                            .show()
                    }
                }.start()
            }
        }
        dialog.show()
    }

    private fun runProotSmokeTest() {
        showOperation("Проверяю PRoot ARM64 и ptrace...")
        Thread {
            val result = RuntimeSmokeTest.run(this)
            runOnUiThread {
                finishOperation(if (result.success) "PRoot: базовая проверка пройдена" else "PRoot: проверка не пройдена")
                AlertDialog.Builder(this)
                    .setTitle("PRoot / Android smoke test")
                    .setMessage(result.report)
                    .setNeutralButton("КОПИРОВАТЬ ОТЧЁТ") { _, _ ->
                        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        clipboard.setPrimaryClip(
                            android.content.ClipData.newPlainText("NEXUS PRoot report", result.report)
                        )
                        Toast.makeText(this, "Отчёт скопирован. Отправь его для анализа.", Toast.LENGTH_LONG).show()
                    }
                    .setPositiveButton("ЗАКРЫТЬ", null)
                    .show()
            }
        }.start()
    }


    private fun installDebianRootfs() {
        showOperation("Подготовка Debian ARM64...")
        Thread {
            val result = DebianRootfsProvisioner.install(this) { message -> updateOperation(message) }
            runOnUiThread {
                operationOverlay?.visibility = View.GONE
                status.text = if (result.ok) "Debian ARM64 установлен" else "Ошибка установки Debian"
                AlertDialog.Builder(this)
                    .setTitle(if (result.ok) "Debian ARM64" else "Ошибка Debian")
                    .setMessage(result.message)
                    .setPositiveButton("ЗАКРЫТЬ", null)
                    .show()
            }
        }.start()
    }

    private fun testDebianGuest() {
        showOperation("Запускаю Linux-команды внутри Debian...")
        Thread {
            val result = DebianGuestRunner.smokeTest(this)
            runOnUiThread {
                finishOperation(if (result.ok) "Debian / glibc: проверка пройдена" else "Debian: проверка не пройдена")
                AlertDialog.Builder(this)
                    .setTitle("Debian ARM64 / glibc")
                    .setMessage(result.report)
                    .setNeutralButton("КОПИРОВАТЬ ОТЧЁТ") { _, _ ->
                        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("NEXUS Debian report", result.report))
                        Toast.makeText(this, "Отчёт скопирован", Toast.LENGTH_SHORT).show()
                    }
                    .setPositiveButton("ЗАКРЫТЬ", null)
                    .show()
            }
        }.start()
    }

    private fun installBox64() {
        showOperation("Подготовка Box64 для Debian ARM64...")
        Thread {
            val result = Box64Provisioner.installAndTest(this) { message ->
                updateOperation("Box64: $message")
            }
            runOnUiThread {
                operationOverlay?.visibility = View.GONE
                status.text = if (result.ok) "Box64: x86_64 smoke test пройден" else "Box64: установка или тест не пройдены"
                AlertDialog.Builder(this)
                    .setTitle(if (result.ok) "Box64 ARM64 → x86_64" else "Ошибка Box64")
                    .setMessage(result.report)
                    .setNeutralButton("КОПИРОВАТЬ ОТЧЁТ") { _, _ ->
                        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("NEXUS Box64 report", result.report))
                        Toast.makeText(this, "Отчёт Box64 скопирован", Toast.LENGTH_SHORT).show()
                    }
                    .setPositiveButton("ЗАКРЫТЬ", null)
                    .show()
            }
        }.start()
    }

    private fun openLinuxDisplay() {
        showOperation("Подготавливаю Linux-графику...")
        Thread {
            val result = LinuxDisplayProvisioner.start(this) { message ->
                updateOperation("Linux display: $message")
            }
            runOnUiThread {
                finishOperation(if (result.ok) "Linux display запущен" else "Linux display не запущен")
                if (result.ok) {
                    startActivity(Intent(this, VncDisplayActivity::class.java))
                } else {
                    AlertDialog.Builder(this)
                        .setTitle("Не удалось запустить Linux display")
                        .setMessage(result.report)
                        .setNeutralButton("КОПИРОВАТЬ ОТЧЁТ") { _, _ ->
                            val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                            clipboard.setPrimaryClip(android.content.ClipData.newPlainText("NEXUS Linux display report", result.report))
                        }
                        .setPositiveButton("ЗАКРЫТЬ", null)
                        .show()
                }
            }
        }.start()
    }

    private fun installJavaRuntime() {
        showOperation("Устанавливаю x86_64 Java через Box64...")
        Thread {
            val result = JavaRuntimeProvisioner.installAndTest(this) { message ->
                updateOperation("Java: $message")
            }
            runOnUiThread {
                finishOperation(if (result.ok) "Java x86_64 запускается через Box64" else "Java: установка или запуск не пройдены")
                AlertDialog.Builder(this)
                    .setTitle(if (result.ok) "Java x86_64 готова" else "Ошибка Java")
                    .setMessage(result.report)
                    .setNeutralButton("КОПИРОВАТЬ ОТЧЁТ") { _, _ ->
                        val clipboard = getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager
                        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("NEXUS Java report", result.report))
                        Toast.makeText(this, "Отчёт Java скопирован", Toast.LENGTH_SHORT).show()
                    }
                    .setPositiveButton("ЗАКРЫТЬ", null)
                    .show()
            }
        }.start()
    }

    private fun showRuntimeReadiness() {
        val memory = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        memory.getMemoryInfo(memoryInfo)
        val report = RuntimeReadiness.assess(
            Build.SUPPORTED_ABIS.toList(),
            memoryInfo.totalMem,
            memoryInfo.availMem,
            Build.VERSION.SDK_INT
        )
        AlertDialog.Builder(this)
            .setTitle("Готовность x86_64 runtime")
            .setMessage(report)
            .setPositiveButton("ПОНЯТНО", null)
            .show()
    }

    private fun showDeviceDiagnostics() {
        val memory = getSystemService(ACTIVITY_SERVICE) as ActivityManager
        val memoryInfo = ActivityManager.MemoryInfo()
        memory.getMemoryInfo(memoryInfo)
        val totalRamGb = memoryInfo.totalMem / (1024.0 * 1024.0 * 1024.0)
        val availableRamGb = memoryInfo.availMem / (1024.0 * 1024.0 * 1024.0)
        val abis = Build.SUPPORTED_ABIS.joinToString(", ")
        val nativeArm64 = Build.SUPPORTED_ABIS.any { it == "arm64-v8a" }
        val report = """
            Модель: ${Build.MANUFACTURER} ${Build.MODEL}
            Android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})
            ABI: $abis
            ARM64: ${if (nativeArm64) "поддерживается" else "не обнаружен"}
            ОЗУ всего: ${String.format(Locale.US, "%.2f", totalRamGb)} ГБ
            ОЗУ свободно сейчас: ${String.format(Locale.US, "%.2f", availableRamGb)} ГБ

            ВАЖНО:
            Это диагностика Android, а не подтверждение совместимости VimeWorld.
            Для запуска Linux-клиента отдельно нужны проверка архитектуры DEB,
            совместимый glibc/runtime, Java и графический стек.
        """.trimIndent()
        AlertDialog.Builder(this)
            .setTitle("Диагностика устройства")
            .setMessage(report)
            .setPositiveButton("ЗАКРЫТЬ", null)
            .show()
    }
}

private class TouchController(
    context: android.content.Context,
    private val onStatus: (String) -> Unit
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var joyX = 0f
    private var joyY = 0f
    private var joystickPointerId: Int? = null
    private val pressedButtons = mutableMapOf<Int, Int>()
    private val names = listOf("УДАР", "ПРЫЖОК", "ИНВЕНТАРЬ", "ПРИСЕСТЬ")

    private fun buttonIndexAt(x: Float, y: Float): Int {
        val bw = width * 0.13f
        val bh = height * 0.16f
        val sx = width * 0.69f
        val sy = height * 0.58f
        names.indices.forEach { index ->
            val left = sx + (index % 2) * (bw + 14f)
            val top = sy + (index / 2) * (bh + 12f)
            if (x in left..(left + bw) && y in top..(top + bh)) return index
        }
        return -1
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val cx = w * 0.15f
        val cy = h * 0.70f
        val radius = h * 0.12f

        paint.color = 0x553C91D8
        canvas.drawCircle(cx, cy, radius * 1.55f, paint)
        paint.color = 0xFF8BCBFF.toInt()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 4f
        canvas.drawCircle(cx, cy, radius * 1.55f, paint)
        paint.style = Paint.Style.FILL
        paint.color = 0xCC2B75B8.toInt()
        val knobX = if (joystickPointerId != null) joyX else cx
        val knobY = if (joystickPointerId != null) joyY else cy
        canvas.drawCircle(knobX, knobY, radius * 0.72f, paint)

        val bw = w * 0.13f
        val bh = h * 0.16f
        val sx = w * 0.69f
        val sy = h * 0.58f
        names.forEachIndexed { index, name ->
            val x = sx + (index % 2) * (bw + 14f)
            val y = sy + (index / 2) * (bh + 12f)
            val isPressed = pressedButtons.values.contains(index)
            paint.color = if (isPressed) 0xFF286CA5.toInt() else 0xAA182B42.toInt()
            canvas.drawRoundRect(x, y, x + bw, y + bh, 16f, 16f, paint)
            paint.color = 0xFF9BCBFA.toInt()
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f
            canvas.drawRoundRect(x, y, x + bw, y + bh, 16f, 16f, paint)
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = 15f
            canvas.drawText(name, x + bw / 2, y + bh / 2 + 5f, paint)
        }
        paint.color = Color.WHITE
        paint.textAlign = Paint.Align.CENTER
        paint.textSize = 12f
        val active = pressedButtons.values.distinct().map { names[it] }
        val message = when {
            active.isNotEmpty() -> "Нажато: ${active.joinToString(" + ")}"
            joystickPointerId != null -> "Джойстик активен"
            else -> "Коснись джойстика или кнопок"
        }
        canvas.drawText(message, w * 0.5f, h * 0.18f, paint)
    }

    private fun updatePointer(pointerId: Int, x: Float, y: Float) {
        if (x < width * 0.38f && y > height * 0.35f) {
            if (joystickPointerId == null || joystickPointerId == pointerId) {
                joystickPointerId = pointerId
                val cx = width * 0.15f
                val cy = height * 0.70f
                val limit = height * 0.13f
                joyX = x.coerceIn(cx - limit, cx + limit)
                joyY = y.coerceIn(cy - limit, cy + limit)
            }
            pressedButtons.remove(pointerId)
        } else {
            if (joystickPointerId == pointerId) joystickPointerId = null
            val button = buttonIndexAt(x, y)
            if (button >= 0) pressedButtons[pointerId] = button
            else pressedButtons.remove(pointerId)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    updatePointer(event.getPointerId(i), event.getX(i), event.getY(i))
                }
                val active = pressedButtons.values.distinct().map { names[it] }
                onStatus(if (active.isEmpty()) "Контроллер: касания обрабатываются" else "Контроллер: ${active.joinToString(" + ")}")
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val pointerId = event.getPointerId(event.actionIndex)
                pressedButtons.remove(pointerId)
                if (joystickPointerId == pointerId) joystickPointerId = null
                invalidate()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                pressedButtons.clear()
                joystickPointerId = null
                invalidate()
                return true
            }
        }
        return true
    }
}

