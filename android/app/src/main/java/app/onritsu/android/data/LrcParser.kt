package app.onritsu.android.data

import app.onritsu.android.data.api.SyncedLineDto

object LrcParser {
    private val TIMESTAMP = Regex("""\[\s*(\d+)\s*:\s*(\d+(?:\.\d+)?)\s*]""")
    private val OFFSET = Regex("""^\[\s*offset\s*:\s*([+-]?\d{1,9})\s*]""", RegexOption.IGNORE_CASE)
    private val WORD_TIMESTAMP = Regex("""<\s*\d+\s*:\s*\d+(?:\.\d+)?\s*>""")
    private val SPACES = Regex("""\s+""")

    // A small file can repeat a long line thousands of times.
    private const val MAX_STAMPS_PER_LINE = 50
    private const val MAX_LINES = 5_000
    private const val MAX_TEXT_BYTES = 1024 * 1024

    /** Only timestamps at the start of a line count, like on the server. */
    fun parse(raw: String): List<SyncedLineDto> {
        val out = ArrayList<SyncedLineDto>()
        var offsetSec = 0.0
        var textBytes = 0
        for (line in raw.lineSequence()) {
            val entry = line.trim()
            OFFSET.find(entry)?.let { offsetSec = it.groupValues[1].toInt() / 1000.0 }
            val stamps = ArrayList<Double>()
            var end = 0
            while (true) {
                val match = TIMESTAMP.matchAt(entry, end) ?: break
                if (stamps.size < MAX_STAMPS_PER_LINE) {
                    stamps += match.groupValues[1].toDouble() * 60.0 + match.groupValues[2].toDouble()
                }
                end = match.range.last + 1
            }
            if (stamps.isEmpty()) continue
            val text = withoutWordStamps(entry.substring(end))
            val size = text.toByteArray().size
            val fitting = minOf(stamps.size, MAX_LINES - out.size, if (size == 0) MAX_LINES else (MAX_TEXT_BYTES - textBytes) / size)
            stamps.take(fitting).forEach { out += SyncedLineDto(t = it, text = text) }
            textBytes += fitting * size
            if (fitting < stamps.size) break
        }
        // A positive offset shows the lines earlier.
        return out.map { it.copy(t = (it.t - offsetSec).coerceAtLeast(0.0)) }.sortedBy { it.t }
    }

    /** The enhanced format also has a time in front of every word. */
    private fun withoutWordStamps(text: String): String =
        if (WORD_TIMESTAMP in text) text.replace(WORD_TIMESTAMP, "").replace(SPACES, " ").trim() else text.trim()
}
