package com.nexus.vime

import java.util.Locale

object RuntimeReadiness {
    fun assess(
        supportedAbis: List<String>,
        totalMemoryBytes: Long,
        availableMemoryBytes: Long,
        androidApi: Int
    ): String {
        val arm64 = supportedAbis.any { it == "arm64-v8a" }
        val totalGb = totalMemoryBytes / (1024.0 * 1024.0 * 1024.0)
        val availableGb = availableMemoryBytes / (1024.0 * 1024.0 * 1024.0)
        val out = StringBuilder()

        out.appendLine("Архитектура Android: ${supportedAbis.joinToString().ifBlank { "не определена" }}")
        out.appendLine("Android API: $androidApi")
        out.appendLine("ОЗУ: ${String.format(Locale.US, "%.2f", totalGb)} ГБ всего")
        out.appendLine("Свободно сейчас: ${String.format(Locale.US, "%.2f", availableGb)} ГБ")
        out.appendLine()

        out.appendLine(if (arm64) "1. ARM64: обнаружен." else "1. ARM64: не обнаружен. Этот профиль не подходит.")
        out.appendLine("2. DEB: официальный пакет VimeWorld имеет архитектуру amd64; для него нужен x86_64 runtime.")
        out.appendLine("3. Debian: Debian 12 Bookworm ARM64 / glibc 2.36 подтверждены на POCO F6. Этот экран не проверяет rootfs текущего устройства.")
        out.appendLine("4. Box64: POCO F6 проходит статический x86_64 ELF smoke test. Это не доказывает работу GTK/WebKit или игры.")
        out.appendLine("5. Java: OpenJDK 17 amd64 запускается через Box64 на POCO F6. Окно VimeWorld и игровой процесс пока не подтверждены.")
        out.appendLine("Профиль дисплея: " + if (totalGb <= 5.0) "компактный 960×540" else "стандартный 1280×720")
        out.appendLine()

        when {
            !arm64 -> out.appendLine("ИТОГ: архитектура устройства не соответствует целевой ARM64-среде.")
            totalGb < 4.0 -> out.appendLine("ИТОГ: памяти меньше 4 ГБ. Даже после интеграции runtime запас будет очень ограничен.")
            availableGb < 1.0 -> out.appendLine("ИТОГ: сейчас мало свободной памяти для безопасного теста. Закройте тяжёлые приложения перед будущим запуском.")
            else -> out.appendLine("ИТОГ: аппаратная база ARM64 обнаружена. На POCO F6 базовые runtime-проверки проходят, но окно VimeWorld и запуск игры ещё не подтверждены; этот экран не тестирует программную среду текущего устройства.")
        }
        out.appendLine()
        out.append("Эта проверка оценивает готовность устройства. Она не запускает DEB и не подтверждает совместимость VimeWorld.")
        return out.toString()
    }
}

