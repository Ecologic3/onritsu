package app.onritsu.android.data

import app.onritsu.android.data.api.SyncedLineDto

object LrcParser {
    private val LEADING_TIMESTAMP = Regex("""^\[\s*(\d+)\s*:\s*(\d+(?:\.\d+)?)\s*]""")

    /** Only timestamps at the start of a line count, like on the server. */
    fun parse(raw: String): List<SyncedLineDto> {
        val out = mutableListOf<SyncedLineDto>()
        for (line in raw.lineSequence()) {
            var rest = line.trim()
            val stamps = mutableListOf<Double>()
            while (true) {
                val match = LEADING_TIMESTAMP.find(rest) ?: break
                stamps += match.groupValues[1].toDouble() * 60.0 + match.groupValues[2].toDouble()
                rest = rest.substring(match.range.last + 1)
            }
            stamps.forEach { out += SyncedLineDto(t = it, text = rest.trim()) }
        }
        return out.sortedBy { it.t }
    }
}
