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
        val landscape = activity.resources.displayMetrics.widthPixels >
            activity.resources.displayMetrics.heightPixels
        val page = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(
                dp(if (landscape) 30 else 22),
                dp(if (landscape) 18 else 14),
                dp(if (landscape) 30 else 22),
                dp(if (landscape) 18 else 18)
            )
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(7, 12, 22), Color.rgb(10, 23, 38), Color.rgb(8, 13, 23))
            )
        }

        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val brand = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
        }
        brand.addView(TextView(activity).apply {
            text = "NEXUS"
            textSize = 12f
            letterSpacing = 0.24f
            setTextColor(accent)
            typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
        })
        brand.addView(TextView(activity).apply {
            text = "VIME WORLD"
            textSize = 10f
            letterSpacing = 0.16f
            setTextColor(muted)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        header.addView(brand, LinearLayout.LayoutParams(0, -2, 1f))

        fun headerAction(glyph: String, description: String, tint: Int, action: () -> Unit): TextView =
            TextView(activity).apply {
                text = glyph
                textSize = 22f
                gravity = Gravity.CENTER
                setTextColor(tint)
                background = outlined(panel2, 15, Color.argb(55, 119, 169, 208))
                isClickable = true
                isFocusable = true
                contentDescription = description
                setOnClickListener { action() }
            }

        header.addView(headerAction("≡", "Открыть журнал запуска", white, onLogs),
            LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginEnd = dp(8) })
        header.addView(headerAction("↻", "Проверить обновления лаунчера", accent, onUpdate),
            LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginEnd = dp(8) })
        header.addView(headerAction("⚙", "Открыть настройки", white) { showSettings() },
            LinearLayout.LayoutParams(dp(46), dp(46)))
        page.addView(header, LinearLayout.LayoutParams(-1, dp(50)))

        page.addView(space(if (landscape) 14 else 22))
        val hero = LinearLayout(activity).apply {
            orientation = if (landscape) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(if (landscape) 28 else 20), dp(if (landscape) 24 else 26),
                dp(if (landscape) 28 else 20), dp(if (landscape) 24 else 26))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(20, 39, 59), Color.rgb(15, 27, 43), Color.rgb(13, 22, 36))
            ).apply {
                cornerRadius = dp(26).toFloat()
                setStroke(dp(1), Color.argb(90, 91, 174, 226))
            }
            elevation = dp(8).toFloat()
        }

        val identity = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (landscape) Gravity.CENTER_VERTICAL else Gravity.CENTER
        }
        val mark = TextView(activity).apply {
            text = "N"
            textSize = if (landscape) 48f else 42f
            gravity = Gravity.CENTER
            setTextColor(white)
            typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Color.rgb(45, 157, 231), Color.rgb(37, 91, 174))
            ).apply {
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), Color.argb(130, 170, 224, 255))
            }
            elevation = dp(6).toFloat()
        }
        identity.addView(mark, LinearLayout.LayoutParams(dp(landscape.let { if (it) 78 else 70 }),
            dp(if (landscape) 78 else 70)).apply {
            gravity = if (landscape) Gravity.START else Gravity.CENTER_HORIZONTAL
        })
        identity.addView(space(14))
        identity.addView(TextView(activity).apply {
            text = "ТВОЙ МИР.\nТВОЙ СТАРТ."
            textSize = if (landscape) 28f else 27f
            setTextColor(white)
            typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
            gravity = if (landscape) Gravity.START else Gravity.CENTER
            letterSpacing = 0.025f
            setLineSpacing(dp(1).toFloat(), 1f)
        })
        identity.addView(space(8))
        identity.addView(TextView(activity).apply {
            text = "VimeWorld на Android"
            textSize = 14f
            setTextColor(Color.rgb(160, 190, 216))
            gravity = if (landscape) Gravity.START else Gravity.CENTER
        })
        identity.addView(space(16))
        val edition = TextView(activity).apply {
            text = "NEXUS EDITION   •   ${BuildConfig.VERSION_NAME}"
            textSize = 9f
            letterSpacing = 0.10f
            setTextColor(accent)
            gravity = if (landscape) Gravity.START else Gravity.CENTER
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        identity.addView(edition)

        val launch = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(if (landscape) 22 else 0), dp(if (landscape) 0 else 24),
                dp(if (landscape) 0 else 0), 0)
        }
        val play = TextView(activity).apply {
            text = "▶   ИГРАТЬ"
            textSize = 18f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(4, 24, 22))
            typeface = Typeface.create("sans-serif-black", Typeface.NORMAL)
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.rgb(80, 225, 167), Color.rgb(42, 190, 143))
            ).apply {
                cornerRadius = dp(17).toFloat()
                setStroke(dp(1), Color.argb(120, 194, 255, 227))
            }
            isClickable = true
            isFocusable = true
            contentDescription = "Запустить VimeWorld"
            setPadding(dp(20), 0, dp(20), 0)
            elevation = dp(7).toFloat()
            setOnClickListener { onPlay() }
        }
        launch.addView(play, LinearLayout.LayoutParams(
            if (landscape) dp(230) else dp(260), dp(62)))
        launch.addView(space(10))
        launch.addView(TextView(activity).apply {
            text = "ЗАПУСК И ПРОВЕРКИ В ОДНОМ МЕСТЕ"
            textSize = 9f
            letterSpacing = 0.08f
            gravity = Gravity.CENTER
            setTextColor(muted)
        })

        hero.addView(identity, LinearLayout.LayoutParams(
            if (landscape) 0 else -1, -2, if (landscape) 1f else 0f))
        hero.addView(launch, LinearLayout.LayoutParams(
            if (landscape) -2 else -1, -2))
        page.addView(hero, LinearLayout.LayoutParams(-1, -2))

        page.addView(space(if (landscape) 14 else 18))
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(13), dp(10), dp(13), dp(10))
            background = outlined(Color.argb(95, 18, 30, 45), 14,
                Color.argb(45, 111, 158, 194))
        }
        footer.addView(TextView(activity).apply {
            text = "◆"
            textSize = 9f
            setTextColor(green)
        })
        footer.addView(spaceHorizontal(8))
        footer.addView(TextView(activity).apply {
            text = "ANDROID EDITION"
            textSize = 9f
            letterSpacing = 0.12f
            setTextColor(muted)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        footer.addView(spaceHorizontal(12))
        footer.addView(View(activity).apply {
            setBackgroundColor(Color.argb(70, 150, 178, 204))
        }, LinearLayout.LayoutParams(dp(1), dp(12)))
        footer.addView(spaceHorizontal(12))
        footer.addView(TextView(activity).apply {
            text = "ARM64  /  BOX64"
            textSize = 9f
            letterSpacing = 0.10f
            setTextColor(muted)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        })
        page.addView(footer, LinearLayout.LayoutParams(-2, -2))
        page.addView(space(8))
        page.addView(TextView(activity).apply {
            text = "Открытая среда запуска • NEXUS"
            textSize = 10f
            gravity = Gravity.CENTER
            setTextColor(Color.rgb(100, 120, 143))
        }, LinearLayout.LayoutParams(-1, -2))

        detachStatusView()
        return page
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
        settingRow(content, "Копировать диагностику VimeWorld", "Скопировать полный отчёт последнего запуска", "⇧", onCopyDiagnostics)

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

