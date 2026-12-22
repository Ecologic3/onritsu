package app.onritsu.android.data

import app.onritsu.android.data.api.SyncedLineDto

object LrcParser {
    private val TIMESTAMP_REGEX = Regex("""\[(\d+):(\d+(?:\.\d+)?)\]""")

    fun parse(raw: String): List<SyncedLineDto> {
        val out = mutableListOf<SyncedLineDto>()
        for (line in raw.lineSequence()) {
            val trimmed = line.trim()
            val matches = TIMESTAMP_REGEX.findAll(trimmed).toList()
            if (matches.isEmpty()) continue
            val text = trimmed.replace(TIMESTAMP_REGEX, "").trim()
            for (m in matches) {
                val mins = m.groupValues[1].toDoubleOrNull() ?: continue
                val secs = m.groupValues[2].toDoubleOrNull() ?: continue
                out += SyncedLineDto(t = (mins * 60.0 + secs).coerceAtLeast(0.0), text = text)
            }
        }
        return out.sortedBy { it.t }
    }
}
