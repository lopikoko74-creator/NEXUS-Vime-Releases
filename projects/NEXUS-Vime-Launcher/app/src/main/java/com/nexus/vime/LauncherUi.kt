package com.nexus.vime

import android.app.Activity
import android.graphics.Color
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView

class LauncherUi(
    private val activity: Activity,
    private val onPlay: () -> Unit,
    private val onSettings: () -> Unit,
    private val onUpdate: () -> Unit,
    private val onChooseDeb: () -> Unit,
    private val onDiagnostics: () -> Unit,
    private val onProotTest: () -> Unit,
    private val onReadiness: () -> Unit,
    private val onInstallDebian: () -> Unit,
    private val onDebianTest: () -> Unit,
    private val onBox64: () -> Unit,
    private val onJava: () -> Unit,
    private val onDisplay: () -> Unit,
    private val onAbout: () -> Unit,
    private val onLogs: () -> Unit,
    private val onCopyDiagnostics: () -> Unit
) {
    private val bg = Color.rgb(9, 13, 21)
    private val panel = Color.rgb(19, 27, 40)
    private val panel2 = Color.rgb(25, 36, 52)
    private val muted = Color.rgb(151, 167, 188)
    private val white = Color.rgb(241, 246, 252)
    private val accent = Color.rgb(83, 190, 255)
    private val green = Color.rgb(48, 190, 135)

    val statusView = TextView(activity).apply {
        visibility = View.GONE
        text = "Лаунчер готов. Среда запуска настраивается."
        textSize = 12f
        setTextColor(muted)
        setPadding(dp(14), dp(10), dp(14), dp(10))
        background = rounded(panel2, 12)
    }

    fun create(): View = homePage()

    /**
     * Minimal game-first launcher surface.
     * Settings remain reachable by long-pressing the title so diagnostics
     * are available without adding visual clutter to the home screen.
     */
    private fun homePage(): View {
        val root = android.widget.FrameLayout(activity)
        root.setBackgroundColor(Color.rgb(52, 126, 207))
        root.addView(PixelWorldScene(activity), android.widget.FrameLayout.LayoutParams(-1, -1))

        fun roundAction(glyph: String, description: String, action: () -> Unit): TextView =
            TextView(activity).apply {
                text = glyph
                textSize = 25f
                gravity = Gravity.CENTER
                setTextColor(Color.BLACK)
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                background = GradientDrawable().apply {
                    setColor(Color.argb(238, 255, 255, 255))
                    shape = GradientDrawable.OVAL
                    setStroke(dp(3), Color.BLACK)
                }
                elevation = dp(5).toFloat()
                contentDescription = description
                isClickable = true
                isFocusable = true
                setOnClickListener { action() }
            }

        val menuButton = roundAction("☰", "Открыть меню") { }
        val menuParams = android.widget.FrameLayout.LayoutParams(dp(58), dp(58), Gravity.TOP or Gravity.RIGHT)
        menuParams.setMargins(0, dp(18), dp(18), 0)
        root.addView(menuButton, menuParams)
        menuButton.setOnClickListener {
            val popup = PopupMenu(activity, menuButton)
            popup.menu.add("Журнал запуска").setOnMenuItemClickListener { onLogs(); true }
            popup.menu.add("Копировать диагностику").setOnMenuItemClickListener { onCopyDiagnostics(); true }
            popup.menu.add("Проверить обновления").setOnMenuItemClickListener { onUpdate(); true }
            popup.menu.add("Настройки").setOnMenuItemClickListener { showSettings(); true }
            popup.menu.add("О лаунчере").setOnMenuItemClickListener { onAbout(); true }
            popup.show()
        }

        val profile = roundAction("♙", "Профиль и настройки") { }
        val profileParams = android.widget.FrameLayout.LayoutParams(dp(58), dp(58), Gravity.TOP or Gravity.RIGHT)
        profileParams.setMargins(0, dp(18), dp(92), 0)
        root.addView(profile, profileParams)
        profile.setOnClickListener { showUserMenu(profile) }

        val logo = TextView(activity).apply {
            text = "N"
            textSize = 190f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(29, 183, 255))
            typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
            setShadowLayer(dp(2).toFloat(), 0f, dp(8).toFloat(), Color.argb(170, 0, 0, 0))
            setPadding(dp(10), 0, dp(10), dp(8))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(44).toFloat()
            }
            elevation = dp(12).toFloat()
            contentDescription = "NEXUS"
        }
        val logoParams = android.widget.FrameLayout.LayoutParams(dp(190), dp(220), Gravity.LEFT or Gravity.CENTER_VERTICAL)
        logoParams.leftMargin = dp(54)
        root.addView(logo, logoParams)

        val playOuter = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(7), dp(7), dp(7), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                cornerRadius = dp(42).toFloat()
            }
            elevation = dp(14).toFloat()
            isClickable = true
            isFocusable = true
            contentDescription = "Запустить VimeWorld"
            setOnClickListener { onPlay() }
        }
        val play = TextView(activity).apply {
            text = "СТАРТ"
            textSize = 27f
            gravity = Gravity.CENTER
            setTextColor(Color.BLACK)
            typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
            setShadowLayer(dp(1).toFloat(), 0f, dp(2).toFloat(), Color.WHITE)
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.rgb(35, 190, 255), Color.rgb(0, 157, 244))
            ).apply { cornerRadius = dp(34).toFloat() }
        }
        playOuter.addView(play, LinearLayout.LayoutParams(-1, -1))
        val playParams = android.widget.FrameLayout.LayoutParams(dp(310), dp(104), Gravity.RIGHT or Gravity.CENTER_VERTICAL)
        playParams.rightMargin = dp(48)
        root.addView(playOuter, playParams)

        val diagnosticButton = TextView(activity).apply {
            text = "СОБРАТЬ ДИАГНОСТИКУ"
            textSize = 12f
            letterSpacing = 0.06f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = GradientDrawable().apply {
                setColor(Color.rgb(20, 42, 67))
                cornerRadius = dp(15).toFloat()
                setStroke(dp(1), Color.rgb(83, 190, 255))
            }
            elevation = dp(5).toFloat()
            isClickable = true
            isFocusable = true
            contentDescription = "Собрать и скопировать техническую диагностику VimeWorld"
            setOnClickListener { onCopyDiagnostics() }
        }
        val diagnosticParams = android.widget.FrameLayout.LayoutParams(dp(310), dp(48), Gravity.RIGHT or Gravity.CENTER_VERTICAL)
        diagnosticParams.rightMargin = dp(48)
        diagnosticParams.topMargin = dp(128)
        root.addView(diagnosticButton, diagnosticParams)

        val version = TextView(activity).apply {
            text = "NEXUS VIME  •  ${BuildConfig.VERSION_NAME}"
            textSize = 10f
            letterSpacing = 0.12f
            setTextColor(Color.WHITE)
            setShadowLayer(dp(3).toFloat(), 0f, dp(1).toFloat(), Color.BLACK)
            gravity = Gravity.CENTER
        }
        val versionParams = android.widget.FrameLayout.LayoutParams(-2, dp(24), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
        versionParams.bottomMargin = dp(8)
        root.addView(version, versionParams)

        detachStatusView()
        return root
    }

    private fun settingsPage(): View {
        val content = column()
        content.addView(topBar("НАСТРОЙКИ", false))
        content.addView(space(16))
        content.addView(TextView(activity).apply {
            text = "Настройки и инструменты"
            textSize = 25f
            setTextColor(white)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        content.addView(space(6))
        content.addView(label("Все проверки и системные действия собраны здесь.", muted, 13f, false))
        content.addView(space(18))

        section(content, "ИГРОВЫЕ ФАЙЛЫ", "Управление установочным пакетом")
        settingRow(content, "Выбрать VimeWorld.deb", "Проверить архитектуру и метаданные пакета", "▣", onChooseDeb)
        settingRow(content, "Обновить лаунчер", "Проверить GitHub Releases и установить обновление", "↻", onUpdate)

        section(content, "LINUX-СРЕДА", "Установка и проверка компонентов")
        settingRow(content, "Установить Debian ARM64", "Развернуть Debian Bookworm внутри приложения", "↓", onInstallDebian)
        settingRow(content, "Тест Debian / glibc", "Проверить гостевую систему и системную библиотеку", "⌘", onDebianTest)
        settingRow(content, "Установить и проверить Box64", "Собрать runtime и выполнить x86_64 smoke test", "⚡", onBox64)
        settingRow(content, "Установить Java x86_64", "OpenJDK 17 amd64 и проверка запуска через Box64", "☕", onJava)
        settingRow(content, "Открыть Linux-экран", "Установить Xvfb и подключить встроенный VNC-дисплей", "▣", onDisplay)

        section(content, "ДИАГНОСТИКА", "Информация об устройстве и совместимости")
        settingRow(content, "Диагностика устройства", "Модель, Android, ABI и оперативная память", "▤", onDiagnostics)
        settingRow(content, "Тест PRoot на Android", "Проверить ARM64 PRoot и запуск команд", "✓", onProotTest)
        settingRow(content, "Готовность x86_64", "Оценить доступные ресурсы и ABI устройства", "◉", onReadiness)
        settingRow(content, "Журнал запуска", "Посмотреть и скопировать сохранённый отчёт", "≡", onLogs)
        settingRow(content, "Собрать диагностику VimeWorld", "Скопировать короткий технический отчёт с ключевыми причинами сбоя", "⇧", onCopyDiagnostics)

        content.addView(space(14))
        content.addView(space(12))
        content.addView(actionButton("←   НА ГЛАВНУЮ", panel2, white, 48, 13f) { showHome() })
        content.addView(space(18))
        return pageContainer(content)
    }

    private fun showHome() {
        detachStatusView()
        activity.setContentView(homePage())
    }

    private fun showSettings() {
        detachStatusView()
        activity.setContentView(settingsPage())
    }

    private fun detachStatusView() {
        (statusView.parent as? ViewGroup)?.removeView(statusView)
    }

    private fun pageContainer(content: LinearLayout): View {
        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            clipToPadding = false
            setPadding(dp(18), dp(10), dp(18), dp(22))
            setBackgroundColor(bg)
            addView(content, ViewGroup.LayoutParams(-1, -2))
        }
        return scroll
    }

    private fun topBar(title: String, home: Boolean): View {
        val bar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val heading = column()
        heading.addView(TextView(activity).apply {
            text = "NEXUS / VIME"
            textSize = 19f
            setTextColor(white)
            typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
        })
        heading.addView(label(title, muted, 10f, true))
        bar.addView(heading, LinearLayout.LayoutParams(0, -2, 1f))
        val user = TextView(activity).apply {
            text = "♙"
            textSize = 25f
            gravity = Gravity.CENTER
            setTextColor(white)
            background = rounded(panel2, 18)
            setOnClickListener { showUserMenu(this) }
        }
        bar.addView(user, LinearLayout.LayoutParams(dp(48), dp(48)))
        return bar
    }

    private fun showUserMenu(anchor: View) {
        PopupMenu(activity, anchor).apply {
            menu.add("Настройки").setOnMenuItemClickListener { showSettings(); true }
            menu.add("О лаунчере").setOnMenuItemClickListener { onAbout(); true }
            show()
        }
    }

    private fun section(parent: LinearLayout, title: String, subtitle: String) {
        parent.addView(space(15))
        parent.addView(label(title, accent, 11f, true))
        parent.addView(space(4))
        parent.addView(label(subtitle, muted, 12f, false))
        parent.addView(space(8))
    }

    private fun settingRow(parent: LinearLayout, title: String, subtitle: String, glyph: String, action: () -> Unit) {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(13), dp(12), dp(13), dp(12))
            background = rounded(panel, 15)
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
        }
        val icon = TextView(activity).apply {
            text = glyph
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(accent)
            background = rounded(panel2, 12)
        }
        row.addView(icon, LinearLayout.LayoutParams(dp(42), dp(42)))
        val texts = column().apply {
            setPadding(dp(12), 0, dp(6), 0)
            addView(TextView(activity).apply {
                text = title
                textSize = 14f
                setTextColor(white)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            })
            addView(space(3))
            addView(label(subtitle, muted, 11f, false))
        }
        row.addView(texts, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(label("›", muted, 24f, false))
        parent.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
    }

    private fun infoTile(title: String, value: String, detail: String, color: Int): View {
        val tile = column().apply {
            setPadding(dp(13), dp(12), dp(10), dp(12))
            background = rounded(panel, 16)
            addView(label(title, muted, 10f, true))
            addView(space(5))
            addView(label(value, color, 15f, true))
            addView(space(3))
            addView(label(detail, muted, 10f, false))
        }
        return tile
    }

    private fun actionButton(text: String, fill: Int, foreground: Int, height: Int, size: Float, action: () -> Unit): View {
        return TextView(activity).apply {
            this.text = text
            textSize = size
            gravity = Gravity.CENTER
            setTextColor(foreground)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            background = rounded(fill, 15)
            isClickable = true
            isFocusable = true
            setPadding(dp(12), 0, dp(12), 0)
            elevation = dp(2).toFloat()
            setOnClickListener { action() }
            layoutParams = LinearLayout.LayoutParams(-1, dp(height))
        }
    }

    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun label(text: String, color: Int, size: Float, bold: Boolean) = TextView(activity).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }
    private fun space(height: Int) = View(activity).apply { layoutParams = LinearLayout.LayoutParams(1, dp(height)) }
    private fun spaceHorizontal(width: Int) = View(activity).apply { layoutParams = LinearLayout.LayoutParams(dp(width), 1) }
    private fun dp(value: Int): Int = (value * activity.resources.displayMetrics.density).toInt()
    private fun outlined(color: Int, radius: Int, stroke: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        setStroke(dp(1), stroke)
    }
    private fun rounded(color: Int, radius: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
}



/** Lightweight, fully offline voxel landscape painted natively for the launcher home screen. */
private class PixelWorldScene(context: android.content.Context) : View(context) {
    private val paint = Paint().apply { isAntiAlias = false }
    private fun rect(c: Canvas, color: Int, l: Float, t: Float, r: Float, b: Float) {
        paint.color = color
        c.drawRect(l, t, r, b, paint)
    }
    private fun polygon(c: Canvas, color: Int, vararg points: Float) {
        val path = Path()
        path.moveTo(points[0], points[1])
        var i = 2
        while (i < points.size) { path.lineTo(points[i], points[i + 1]); i += 2 }
        path.close()
        paint.color = color
        c.drawPath(path, paint)
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val save = canvas.save()
        canvas.scale(width / 1000f, height / 600f)
        val sky = android.graphics.LinearGradient(0f, 0f, 0f, 600f,
            intArrayOf(Color.rgb(27, 105, 207), Color.rgb(77, 157, 244), Color.rgb(36, 105, 190)),
            null, android.graphics.Shader.TileMode.CLAMP)
        paint.shader = sky
        canvas.drawRect(0f, 0f, 1000f, 600f, paint)
        paint.shader = null

        // Water basin and sandy/stone bed.
        polygon(canvas, Color.rgb(72, 143, 196), 210f,0f, 1000f,0f, 1000f,390f, 760f,350f, 650f,410f, 520f,370f, 380f,430f, 250f,350f)
        polygon(canvas, Color.rgb(107, 91, 73), 205f,0f, 1000f,0f, 1000f,305f, 820f,315f, 720f,370f, 570f,350f, 430f,410f, 300f,345f)
        polygon(canvas, Color.rgb(126, 111, 89), 250f,0f, 1000f,0f, 1000f,260f, 850f,282f, 735f,330f, 590f,315f, 470f,370f, 330f,310f)
        // Far bank.
        rect(canvas, Color.rgb(89, 55, 34), 0f,0f,235f,245f)
        rect(canvas, Color.rgb(63, 39, 27), 195f,0f,235f,250f)
        rect(canvas, Color.rgb(118, 74, 42), 0f,0f,220f,18f)
        // Foreground grass terraces.
        polygon(canvas, Color.rgb(67, 132, 28), 0f,355f, 275f,355f, 330f,420f, 475f,420f, 520f,500f, 1000f,500f, 1000f,600f, 0f,600f)
        polygon(canvas, Color.rgb(111, 177, 42), 0f,340f, 275f,340f, 330f,405f, 470f,405f, 520f,475f, 1000f,475f, 1000f,600f, 0f,600f)
        // Dirt block faces.
        rect(canvas, Color.rgb(115, 70, 39), 0f,355f,285f,600f)
        rect(canvas, Color.rgb(139, 86, 45), 0f,355f,285f,377f)
        rect(canvas, Color.rgb(104, 61, 35), 280f,405f,475f,600f)
        rect(canvas, Color.rgb(147, 91, 46), 280f,405f,475f,428f)
        rect(canvas, Color.rgb(117, 69, 37), 480f,475f,1000f,600f)
        rect(canvas, Color.rgb(153, 94, 47), 480f,475f,1000f,498f)
        // Grass tops and block steps.
        rect(canvas, Color.rgb(111, 181, 42), 0f,337f,275f,359f)
        rect(canvas, Color.rgb(139, 201, 53), 0f,337f,275f,346f)
        rect(canvas, Color.rgb(91, 155, 33), 280f,387f,475f,410f)
        rect(canvas, Color.rgb(137, 195, 48), 280f,387f,475f,396f)
        rect(canvas, Color.rgb(118, 185, 42), 480f,457f,1000f,480f)
        rect(canvas, Color.rgb(148, 205, 55), 480f,457f,1000f,466f)
        // Pixelated grass tufts and foliage.
        val greens = intArrayOf(Color.rgb(35,91,20), Color.rgb(49,116,22), Color.rgb(76,143,28), Color.rgb(25,75,18))
        for (i in 0..28) {
            val x = ((i * 137 + 41) % 980).toFloat()
            val y = if (x < 270f) 315f else if (x < 480f) 370f else 440f
            rect(canvas, greens[i % greens.size], x, y - (i % 4) * 7f, x + 13f, y + 9f)
            rect(canvas, greens[(i + 2) % greens.size], x + 5f, y - 13f, x + 10f, y + 2f)
        }
        // Subtle block highlights in water.
        for (i in 0..16) {
            val x = 285f + (i * 43f)
            val y = 55f + ((i * 29) % 220)
            rect(canvas, Color.argb(35, 220, 240, 255), x, y, x + 24f, y + 5f)
        }
        canvas.restoreToCount(save)
    }
}
