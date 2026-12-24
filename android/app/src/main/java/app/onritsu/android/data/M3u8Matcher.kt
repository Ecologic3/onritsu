package app.onritsu.android.data

import app.onritsu.android.data.db.TrackEntity
import java.io.ByteArrayOutputStream
import java.text.Normalizer
import kotlin.math.abs

data class M3u8Match(
    val trackIds: List<String>,
    val unmatched: List<String>,
)

/**
 * Finds the library tracks an `.m3u8` file means, with the same rules as the server. An entry that
 * could mean several tracks stays unmatched instead of picking one.
 */
class M3u8Matcher(tracks: List<TrackEntity>) {
    private class Candidate(
        val id: String,
        val path: List<String>,
        val artist: String,
        val title: String,
        val durationMs: Long,
    ) {
        val folded: List<String> = path.map { fold(it) }

        fun isNamedBy(names: List<Pair<String, String>>): Boolean {
            fun alike(a: String, b: String) = b.isNotEmpty() && (a.contains(b) || b.contains(a))
            return names.any { (artist, title) -> alike(artist, this.artist) && alike(title, this.title) }
        }

        /** Very short names turn up inside other words, so those need a folder of their own. */
        fun artistIsIn(folders: List<String>): Boolean = artist.isNotEmpty() && folders.map { tagKey(it) }.any { key ->
            key == artist || (artist.codePointCount(0, artist.length) >= 4 && key.contains(artist))
        }
    }

    private class ExtInf(val durationMs: Long, val display: String) {
        /** Every way to read "Artist - Title": either name may contain a dash itself. */
        fun names(): List<Pair<String, String>> = buildList {
            var at = display.indexOf(SEPARATOR)
            var read = 0
            while (at >= 0 && read++ < MAX_SEPARATORS) {
                val artist = tagKey(display.substring(0, at))
                val title = tagKey(display.substring(at + SEPARATOR.length))
                if (artist.isNotEmpty() && title.isNotEmpty()) add(artist to title)
                at = display.indexOf(SEPARATOR, at + SEPARATOR.length)
            }
        }
    }

    private enum class Overlap { DIVERGES, CONTAINED, EXACT }

    /** How well a track's path fits an entry, best last. */
    private data class PathFit(
        val common: Int,
        val overlap: Overlap,
        val sameCase: Boolean,
    ) : Comparable<PathFit> {
        override fun compareTo(other: PathFit): Int =
            compareValuesBy(this, other, { it.common }, { it.overlap }, { it.sameCase })
    }

    private val candidates = tracks.sortedBy { it.relPath }.map { track ->
        Candidate(
            id = track.id,
            path = pathComponents(track.relPath),
            // Untagged files all share this name, so it says nothing about the artist.
            artist = if (track.artist == "Unknown Artist") "" else tagKey(track.artist),
            title = tagKey(track.title),
            durationMs = track.durationMs,
        )
    }.filter { it.path.isNotEmpty() }
    private val byName = candidates.groupBy { it.folded.last() }
    private val byStem = candidates.groupBy { stem(it.folded.last()) }
    private val byTags = candidates
        .filter { it.artist.isNotEmpty() && it.title.isNotEmpty() }
        .groupBy { it.artist to it.title }

    fun match(content: String): M3u8Match {
        val matched = LinkedHashSet<String>()
        val unmatched = ArrayList<String>()
        var extInf: ExtInf? = null
        for (line in content.trimStart('\uFEFF').lineSequence()) {
            val entry = line.trim()
            if (entry.isEmpty()) continue
            if (entry.startsWith("#")) {
                extInf = parseExtInf(entry) ?: extInf
                continue
            }
            val id = find(entry, extInf)
            extInf = null
            if (id != null) matched += id else unmatched += entry
        }
        return M3u8Match(matched.toList(), unmatched)
    }

    private fun find(raw: String, extInf: ExtInf?): String? {
        val forms = entryPaths(raw)
        // Players write the file name as the display text of untagged files. That is no evidence.
        val names = extInf
            ?.takeIf { info -> forms.none { tagKey(stem(it.last())) == tagKey(info.display) } }
            ?.names()
            .orEmpty()
        for (path in forms) {
            val folded = path.map { fold(it) }
            // The same file in another format still counts, but only after the exact name.
            for (options in listOfNotNull(byName[folded.last()], byStem[stem(folded.last())])) {
                bestByPath(path, folded, options, names)?.let { return it.id }
            }
        }
        return onlyByTags(names, extInf?.durationMs ?: 0L)?.id
    }

    private fun bestByPath(
        path: List<String>,
        folded: List<String>,
        options: List<Candidate>,
        names: List<Pair<String, String>>,
    ): Candidate? {
        val fits = options.map { it to pathFit(path, folded, it) }
        val best = fits.maxOf { it.second }
        val bare = best.common == 1 && best.overlap != Overlap.EXACT
        // When only the file name fits, every track with that name is as likely.
        var tied = if (bare) options else fits.filter { it.second.compareTo(best) == 0 }.map { it.first }
        if (tied.size > 1) {
            val first = tied.first()
            val copies = !bare && tied.all {
                it.folded == first.folded && it.title == first.title && it.artist == first.artist
            }
            if (copies) return first
            tied = tied.filter { it.isNamedBy(names) }
        }
        val track = tied.singleOrNull() ?: return null
        val accepted = when {
            best.overlap == Overlap.CONTAINED && bare ->
                names.isEmpty() || track.artist.isEmpty() || track.isNamedBy(names)
            best.overlap != Overlap.DIVERGES -> true
            // Other folders than in the library: "ArtistZ/01 - Intro.mp3" is not ArtistA's intro.
            names.isNotEmpty() -> track.isNamedBy(names)
            else -> best.common >= 3 || track.artistIsIn(folded)
        }
        return track.takeIf { accepted }
    }

    /** Last resort: the one track with this artist and title. */
    private fun onlyByTags(names: List<Pair<String, String>>, durationMs: Long): Candidate? {
        val track = names.flatMap { byTags[it].orEmpty() }.distinct().singleOrNull() ?: return null
        val sameLength = durationMs == 0L || track.durationMs == 0L || abs(durationMs - track.durationMs) <= 10_000L
        return track.takeIf { sameLength }
    }

    private fun pathFit(path: List<String>, folded: List<String>, track: Candidate): PathFit {
        // The file names were matched by the caller, possibly without their extension.
        val above = folded.asReversed().zip(track.folded.asReversed()).drop(1).takeWhile { (a, b) -> a == b }.size
        val common = above + 1
        val overlap = when {
            common == folded.size && common == track.folded.size -> Overlap.EXACT
            common == folded.size || common == track.folded.size -> Overlap.CONTAINED
            else -> Overlap.DIVERGES
        }
        val sameCase = path.asReversed().zip(track.path.asReversed()).take(common).all { (a, b) -> a == b }
        return PathFit(common, overlap, sameCase)
    }

    companion object {
        private const val SEPARATOR = " - "
        private const val EXTINF = "#EXTINF:"

        // A made up playlist could keep the app busy for hours. The server has the same limits.
        private const val MAX_DISPLAY_LENGTH = 500
        private const val MAX_SEPARATORS = 8

        /** One spelling for names that only differ in case or in Unicode composition. */
        fun fold(raw: String): String = nfc(nfc(raw).lowercase())

        /** Letters and digits only, for comparing artist and title names. */
        fun tagKey(raw: String): String {
            val folded = fold(raw)
            return buildString {
                var i = 0
                while (i < folded.length) {
                    val cp = folded.codePointAt(i)
                    if (Character.isLetterOrDigit(cp)) appendCodePoint(cp)
                    i += Character.charCount(cp)
                }
            }
        }

        private fun nfc(raw: String) = Normalizer.normalize(raw, Normalizer.Form.NFC)

        private fun stem(fileName: String) = fileName.substringBeforeLast('.', fileName)

        private fun pathComponents(raw: String): List<String> {
            val out = ArrayList<String>()
            for (part in raw.split('/', '\\')) {
                when (part) {
                    "", "." -> Unit
                    ".." -> out.removeLastOrNull()
                    else -> out += nfc(part)
                }
            }
            return out
        }

        /** The ways to read an entry as a path, the most likely one first. */
        private fun entryPaths(raw: String): List<List<String>> {
            val lower = raw.lowercase()
            val isFileUrl = lower.startsWith("file:")
            val isUrl = isFileUrl || lower.contains("://")
            val path = when {
                isFileUrl -> raw.substringAfter(':')
                isUrl -> raw.substringAfter(':').substringBefore('?').substringBefore('#')
                else -> raw
            }
            val literal = pathComponents(path)
            val decoded = percentDecode(path)?.let { pathComponents(it) }?.takeIf { it != literal }
            // URLs are always escaped. A plain path may just contain a percent sign.
            val forms = if (isUrl) listOfNotNull(decoded, literal) else listOfNotNull(literal, decoded)
            return forms.filter { it.isNotEmpty() }
        }

        private fun percentDecode(raw: String): String? {
            val bytes = raw.toByteArray(Charsets.UTF_8)
            val out = ByteArrayOutputStream(bytes.size)
            var i = 0
            while (i < bytes.size) {
                val hi = bytes.getOrNull(i + 1)?.let { Character.digit(it.toInt(), 16) } ?: -1
                val lo = bytes.getOrNull(i + 2)?.let { Character.digit(it.toInt(), 16) } ?: -1
                if (bytes[i] == '%'.code.toByte() && hi >= 0 && lo >= 0) {
                    out.write(hi * 16 + lo)
                    i += 3
                } else {
                    out.write(bytes[i].toInt())
                    i++
                }
            }
            return LyricsText.decodeStrict(out.toByteArray(), Charsets.UTF_8)
        }

        private fun parseExtInf(line: String): ExtInf? {
            if (!line.startsWith(EXTINF, ignoreCase = true)) return null
            val rest = line.substring(EXTINF.length)
            // Attributes between the duration and the comma may hold quoted commas.
            var quoted = false
            val comma = rest.indices.firstOrNull { i ->
                if (rest[i] == '"') quoted = !quoted
                rest[i] == ',' && !quoted
            } ?: return null
            val display = rest.substring(comma + 1).trim()
            if (display.codePointCount(0, display.length) > MAX_DISPLAY_LENGTH) return null
            val seconds = rest.substring(0, comma).trim().substringBefore(' ').toDoubleOrNull() ?: 0.0
            return ExtInf((seconds * 1000.0).toLong().coerceAtLeast(0L), display)
        }
    }
}
