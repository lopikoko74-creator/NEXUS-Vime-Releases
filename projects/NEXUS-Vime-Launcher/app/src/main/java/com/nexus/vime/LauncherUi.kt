package com.nexus.vime

import android.app.Activity
import android.graphics.Color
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
    private val onLogs: () -> Unit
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
        val landscape = activity.resources.displayMetrics.widthPixels >
            activity.resources.displayMetrics.heightPixels
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(
                dp(if (landscape) 32 else 24),
                dp(20),
                dp(if (landscape) 32 else 24),
                dp(20)
            )
            setBackgroundColor(bg)
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(activity).apply {
            text = "NEXUS VIME"
            textSize = if (landscape) 34f else 30f
            gravity = Gravity.CENTER
            setTextColor(white)
            typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
            isClickable = true
            isFocusable = true
            setOnLongClickListener {
                showSettings()
                true
            }
            contentDescription = "NEXUS VIME"
        }
        header.addView(title, LinearLayout.LayoutParams(0, dp(52), 1f))
        val logs = TextView(activity).apply {
            text = "≡"
            textSize = 23f
            gravity = Gravity.CENTER
            setTextColor(white)
            background = rounded(panel2, 16)
            isClickable = true
            isFocusable = true
            contentDescription = "Открыть журнал запуска"
            setOnClickListener { onLogs() }
        }
        header.addView(logs, LinearLayout.LayoutParams(dp(48), dp(48)).apply {
            marginEnd = dp(8)
        })
        val update = TextView(activity).apply {
            text = "↻"
            textSize = 25f
            gravity = Gravity.CENTER
            setTextColor(accent)
            background = rounded(panel2, 16)
            isClickable = true
            isFocusable = true
            contentDescription = "Проверить обновления лаунчера"
            setOnClickListener { onUpdate() }
        }
        header.addView(update, LinearLayout.LayoutParams(dp(48), dp(48)).apply {
            marginEnd = dp(8)
        })
        val profile = TextView(activity).apply {
            text = "♙"
            textSize = 25f
            gravity = Gravity.CENTER
            setTextColor(white)
            background = rounded(panel2, 16)
            isClickable = true
            isFocusable = true
            contentDescription = "Открыть настройки"
            setOnClickListener { showSettings() }
        }
        header.addView(profile, LinearLayout.LayoutParams(dp(48), dp(48)))
        root.addView(header, LinearLayout.LayoutParams(-1, dp(52)))
        root.addView(space(if (landscape) 28 else 22))

        val play = actionButton(
            "▶   ИГРАТЬ",
            green,
            Color.rgb(5, 25, 23),
            if (landscape) 68 else 62,
            if (landscape) 19f else 17f,
            onPlay
        )
        val buttonWidth = if (landscape) dp(320) else dp(280)
        root.addView(play, LinearLayout.LayoutParams(buttonWidth, dp(if (landscape) 68 else 62)))

        detachStatusView()
        return root
    }

    private fun homePageLandscape(): View = homePage()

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
    private fun rounded(color: Int, radius: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }
}

