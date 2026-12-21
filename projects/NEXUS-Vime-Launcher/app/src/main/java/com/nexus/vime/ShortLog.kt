package com.nexus.vime

/** Keeps shared launch diagnostics short while retaining actionable failures. */
object ShortLog {
    private val important = Regex(
        "(?i)(NEXUS_|error|fatal|exception|failed|cannot|not found|undefined symbol|relocate|needed libs|exit code|ошиб|не удалось|не найден|заверш|запуск|status:|warning|webkit|box64|vimeworld|process tree|gtk)"
    )

    fun isImportant(line: String): Boolean = important.containsMatchIn(line)

    fun compact(input: String, maxLines: Int = 32, maxChars: Int = 5_500): String {
        if (input.isBlank()) return "Журнал пуст."
        val lines = input.lineSequence()
            .map { it.replace(Regex("\\u001B\\[[;\\d]*m"), "").trim() }
            .filter { it.isNotEmpty() }
            .toList()
        if (lines.isEmpty()) return "Журнал пуст."

        val selected = mutableListOf<String>()
        var insideDeepProbe = false
        for (line in lines) {
            val probeStart = line.contains("NEXUS_VIME_OFFICIAL_ENTRYPOINT_BEGIN") ||
                line.contains("NEXUS_VIME_GUI_PROBE_BEGIN")
            val probeEnd = line.contains("NEXUS_VIME_OFFICIAL_ENTRYPOINT_END") ||
                line.contains("NEXUS_VIME_GUI_PROBE_END")
            if (probeStart) insideDeepProbe = true
            if (insideDeepProbe || isImportant(line)) selected += line
            if (probeEnd) insideDeepProbe = false
        }
        if (selected.isEmpty()) selected += lines.takeLast(10)
        val unique = selected.distinct()
        val clipped = unique.takeLast(maxLines).map { line ->
            if (line.length > 240) line.take(237) + "..." else line
        }
        val omitted = (lines.size - clipped.size).coerceAtLeast(0)
        val result = buildString {
            if (omitted > 0) appendLine("… скрыто строк: $omitted")
            clipped.forEach(::appendLine)
        }.trim()
        return if (result.length <= maxChars) result
        else "… начало сокращено\n" + result.takeLast(maxChars - 24)
    }
}

