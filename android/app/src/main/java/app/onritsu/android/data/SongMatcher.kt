package app.onritsu.android.data

import java.text.Normalizer

/** One spelling for text that differs in case, width or accents. */
private fun fold(text: String): String {
    val lower = Normalizer.normalize(text, Normalizer.Form.NFKC).lowercase()
    // The marks of Latin, Greek and Cyrillic letters. Those of Japanese ones make other letters.
    val bare = Normalizer.normalize(lower, Normalizer.Form.NFD).filterNot { it in '\u0300'..'\u036f' }
    return Normalizer.normalize(bare, Normalizer.Form.NFC)
}

private val NUMBERS = setOf(Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER)

private fun isLetterOrNumber(code: Int) = Character.isAlphabetic(code) || Character.getType(code).toByte() in NUMBERS

/** Letters and digits only, or all of a name that has neither. */
private fun key(folded: String): String {
    val letters = buildString { folded.codePoints().filter { isLetterOrNumber(it) }.forEach { appendCodePoint(it) } }
    return letters.ifEmpty { folded.trim() }
}

private val BETWEEN_ARTISTS = Regex("[,;/&+×、()\\[\\]]")
private val WORDS_BETWEEN_ARTISTS =
    listOf(" feat.", " ft.", " vs.", " feat ", " ft ", " vs ", " featuring ", " with ", " and ", " x ")
private val FEATURING = listOf("feat. ", "feat ", "ft. ", "ft ", "featuring ")
private val BETWEEN_WORDS = Regex("[^\\p{L}\\p{N}]+")

/** What a title can say about the same recording. */
private val VERSIONS = setOf(
    "album version",
    "bonus track",
    "explicit",
    "explicit version",
    "lp version",
    "lyric video",
    "lyrics",
    "official audio",
    "official lyric video",
    "official music video",
    "official video",
    "original mix",
    "original version",
    "single version",
)
private val BESIDE_REMASTER =
    setOf("album", "digital", "digitally", "edition", "in", "original", "single", "the", "version")

/** "feat. X", "Remastered 2011" or "Album Version", but not "Live" or "Remix", which are other recordings. */
private fun isAddition(text: String): Boolean {
    val clean = text.trim()
    if (clean.startsWith("with ") || FEATURING.any { clean.startsWith(it) }) return true
    val words = clean.split(BETWEEN_WORDS).filter { it.isNotEmpty() }
    if (words.joinToString(" ") in VERSIONS) return true
    val (remaster, others) = words.partition { it.startsWith("remaster") }
    return remaster.isNotEmpty() && others.all { word -> word in BESIDE_REMASTER || word.all { it in '0'..'9' } }
}

/**
 * Finds songs by the names that another service gives them. The server compares names the same way in
 * `wanted.rs`, and `web/src/lib/wanted.vectors.json` keeps the two alike: change all three.
 * [songs] come in the order in which they count.
 */
class SongMatcher<T>(songs: List<T>, nameOf: (T) -> Name) {
    data class Name(val title: String, val artist: String, val album: String?, val albumArtist: String? = null)

    private class Candidate<T>(val song: T, val artists: List<List<String>>, val album: String)

    private val byTitle = HashMap<String, MutableList<Candidate<T>>>()

    /** The same without what may differ between two names of one recording. */
    private val byPlainTitle = HashMap<String, MutableList<Candidate<T>>>()

    init {
        for (song in songs) {
            val name = nameOf(song)
            val artists = listOfNotNull(name.artist, name.albumArtist).filter { it != "Unknown Artist" }.map { artistKeys(it) }
            val candidate = Candidate(song, artists, nameKey(name.album.orEmpty()))
            byTitle.getOrPut(nameKey(name.title)) { ArrayList() } += candidate
            byPlainTitle.getOrPut(plainTitleKey(name.title)) { ArrayList() } += candidate
        }
    }

    /** The same title counts more than one that only names the same recording, and then the album. */
    fun find(title: String, artist: String, album: String?): T? {
        val artists = artistKeys(artist)
        val albumKey = nameKey(album.orEmpty())
        fun ofArtist(candidates: List<Candidate<T>>?): Candidate<T>? {
            val same = candidates.orEmpty().filter { it.artists.any { names -> holds(names, artists) || holds(artists, names) } }
            return same.firstOrNull { albumKey.isNotEmpty() && it.album == albumKey } ?: same.firstOrNull()
        }
        return (ofArtist(byTitle[nameKey(title)]) ?: ofArtist(byPlainTitle[plainTitleKey(title)]))?.song
    }

    /** [part] stands in [names], however the two are divided. */
    private fun holds(names: List<String>, part: List<String>): Boolean {
        val whole = part.joinToString("")
        return whole.isNotEmpty() && names.indices.any { from ->
            (from + 1..names.size).any { to -> names.subList(from, to).joinToString("") == whole }
        }
    }

    companion object {
        fun nameKey(name: String): String = key(fold(name))

        /** The key of a title without its additions. */
        internal fun plainTitleKey(title: String): String {
            val folded = fold(title)
            var text = buildString {
                var rest = folded
                while (true) {
                    val open = rest.indexOfAny(charArrayOf('(', '['))
                    if (open < 0) break
                    val close = rest.indexOf(if (rest[open] == '(') ')' else ']', open)
                    if (close < 0) break
                    append(rest, 0, if (isAddition(rest.substring(open + 1, close))) open else close + 1)
                    rest = rest.substring(close + 1)
                }
                append(rest)
            }
            while (true) {
                val at = text.lastIndexOf(" - ")
                if (at < 0 || !isAddition(text.substring(at + 3))) break
                text = text.substring(0, at)
            }
            // "Song feat. X (Live)"
            val from = FEATURING.map { text.indexOf(" $it") }.filter { it >= 0 }.minOrNull()
            if (from != null) {
                val to = listOf(" (", " [", " - ").map { text.indexOf(it, from) }.filter { it >= 0 }.minOrNull() ?: text.length
                text = text.removeRange(from, to)
            }
            return key(if (text.isBlank()) folded else text)
        }

        /** The names in "A, B & C feat. D", each without a "The" in front. */
        internal fun artistKeys(name: String): List<String> {
            val folded = fold(name)
            var text = " ${folded.replace(BETWEEN_ARTISTS, " \n ")} "
            for (word in WORDS_BETWEEN_ARTISTS) text = text.replace(word, " \n ")
            val names = text.split('\n')
                .map { it.trim().removePrefix("the ") }
                .filter { part -> part.codePoints().anyMatch { isLetterOrNumber(it) } }
                .map { key(it) }
            return if (names.isEmpty() && folded.isNotBlank()) listOf(key(folded)) else names
        }
    }
}
