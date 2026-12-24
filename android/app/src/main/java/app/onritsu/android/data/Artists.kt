package app.onritsu.android.data

import app.onritsu.android.data.db.TrackEntity
import java.text.Normalizer
import java.util.TreeMap

/**
 * Finds the artists in names like "A, B & C" or "A feat. B", with what all names of a library say
 * together. The server does the same in `artists.rs`, and `artists.vectors.json` of the web app
 * keeps the two alike: change all three.
 */
class Artists(names: Map<String, Int>) {
    /** Keys of the artists, by the name on the songs. */
    private val byName = HashMap<String, List<String>>()

    /** The most common spelling, by key. */
    private val spelling: Map<String, String>

    /** Songs by the key of their whole name. */
    private val songs = HashMap<String, Int>()

    /** Keys of the artists that are named without others somewhere. */
    private val alone = HashSet<String>()

    init {
        val sorted = names.toSortedMap()
        for ((name, count) in sorted) songs.merge(keyOf(name), count, Int::plus)
        sorted.keys.filterNot { maybeSeveral(it) }.mapTo(alone) { keyOf(it) }
        val sure = sorted.keys.associateWith { sureArtists(it) }
        alone += sure.values.flatten().filterNot { maybeSeveral(it) }.map { keyOf(it) }

        val spellings = HashMap<String, TreeMap<String, Int>>()
        for ((name, found) in sure) {
            val artists = found.flatMap { knownArtists(it) }
            for (artist in artists) spellings.getOrPut(keyOf(artist)) { TreeMap() }.merge(artist, sorted.getValue(name), Int::plus)
            byName[name] = artists.map { keyOf(it) }.distinct()
        }
        spelling = spellings.mapValues { (_, found) -> found.entries.first { it.value == found.values.max() }.key }
    }

    /** The keys of the artists a song with this name is by. */
    fun keysOf(name: String): List<String> = byName[name] ?: listOf(keyOf(name))

    fun nameOf(key: String): String = spelling[key] ?: key

    /** What to call the artists of a song with this name. */
    fun namesOf(name: String): List<String> = byName[name]?.map { nameOf(it) } ?: listOf(name)

    /** Whether a song named [name] is by [artist], which can also be a whole name as it is on the songs. */
    fun isBy(name: String, artist: String): Boolean = keyOf(artist).let { it in keysOf(name) || it == keyOf(name) }

    /** Everything but "&" and "+" says for itself that there are several artists, or nearly so. */
    private fun sureArtists(name: String): List<String> {
        val found = ArrayList<Part>()
        for (part in parts(name)) {
            val last = found.lastOrNull()
            if (last != null && part.before == Before.LIST && isAddition(part.text) && keyOf(part.text) !in alone) {
                found[found.lastIndex] = last.copy(text = "${last.text}, ${part.text}")
            } else {
                found += part
            }
        }
        val isList = found.size > 1 && found.drop(1).all { it.before == Before.LIST }
        if (isList && songsOf(name) >= LIST_ACT_SONGS && found.none { keyOf(it.text) in alone }) return listOf(name.trim())

        val out = ArrayList<String>()
        found.forEachIndexed { i, (text, before) ->
            val isLast = found.getOrNull(i + 1)?.before != Before.LIST
            val words = when {
                before == Before.LIST && isLast -> listOf(" & ", " and ")
                before == Before.FEATURING && isLast -> listOf(" & ")
                else -> emptyList()
            }
            // "A, B, & C"
            val skip = if (before == Before.LIST) listOf("& ", "and ").firstOrNull { text.asciiLowercase().startsWith(it) } else null
            val part = text.drop(skip?.length ?: 0)
            val ends = cut(part, words)
            val isSplit = ends.size > 1 && songsOf(part) < ACT_SONGS && ends.drop(1).none { isAddition(it) && keyOf(it) !in alone }
            if (isSplit) out += ends else out += part
        }
        return out.ifEmpty { listOf(name.trim()) }
    }

    /** "A & B" can be two artists or one act, so other songs have to name one of them alone. */
    private fun knownArtists(name: String): List<String> {
        val ends = cut(name, WEAK)
        val known = ends.map { keyOf(it) in alone }
        if (ends.size < 2 || known.all { it }) return ends
        val hasAddition = ends.zip(known).drop(1).any { (end, isKnown) -> !isKnown && isAddition(end) }
        // "Angus & Julia Stone"
        val sharesSurname = !known[0] && ' ' !in ends[0] && ' ' in ends[1]
        return if (songsOf(name) >= ACT_SONGS || hasAddition || sharesSurname || known.none { it }) listOf(name) else ends
    }

    private fun songsOf(name: String) = songs[keyOf(name)] ?: 0

    private enum class Before {
        /** Nothing, or a separator that is never part of a name. */
        SURE, FEATURING, LIST
    }

    private data class Part(val text: String, val before: Before)

    companion object {
        val NONE = Artists(emptyMap())

        /** Acts with a separator in their name. */
        private val ACTS = listOf(
            "above & beyond", "aly & aj", "angus & julia stone", "ashford & simpson", "belle & sebastian",
            "blood, sweat & tears", "brooks & dunn", "captain & tennille", "chloe x halle", "coheed & cambria",
            "crosby, stills & nash", "crosby, stills, nash & young", "dan + shay", "daryl hall & john oates",
            "dimitri vegas & like mike", "earth, wind & fire", "emerson, lake & palmer", "hall & oates",
            "ike & tina turner", "iron & wine", "loggins & messina", "macklemore & ryan lewis", "medeski, martin & wood",
            "mumford & sons", "now, now", "peaches & herb", "peter, paul & mary", "peter, paul and mary", "sam & dave",
            "seals & crofts", "simon & garfunkel", "sonny & cher", "tyler, the creator", "years & years",
        )
        private val WEAK = listOf(" & ", " + ")
        private val SEPARATORS = listOf(
            ";" to Before.SURE, " / " to Before.SURE, " x " to Before.SURE, " × " to Before.SURE, ", " to Before.LIST,
        )
        private val FEATURING = listOf("featuring ", "feat.", "feat ", "ft.", "ft ")

        /** "X & The Y" is one act, and "X, Jr." one person. */
        private val NEVER_ALONE = setOf("the", "jr", "jr.", "sr", "sr.", "friends", "sons", "company")
        private val NEVER_FIRST = listOf("the ", "his ", "her ", "their ")

        /** With this many songs under one name it is an act of its own. */
        private const val ACT_SONGS = 3

        /** The same for lists with commas, which are hardly ever an act. */
        private const val LIST_ACT_SONGS = 5

        fun of(tracks: Collection<TrackEntity>) = Artists(tracks.groupingBy { it.artist }.eachCount())

        /** One spelling for names that differ in case, width or spaces. */
        fun keyOf(name: String): String = Normalizer.normalize(name, Normalizer.Form.NFKC).lowercase()
            .map { if (it.isWhitespace()) ' ' else it }.joinToString("").split(' ').filter { it.isNotEmpty() }.joinToString(" ")

        private fun maybeSeveral(name: String) = parts(name).size > 1 || cut(name, WEAK).size > 1

        /** Keeps the length, unlike [lowercase]. */
        private fun String.asciiLowercase() = String(CharArray(length) { if (this[it] in 'A'..'Z') this[it] + 32 else this[it] })

        private fun String.rangesOf(word: String): List<IntRange> =
            generateSequence(indexOf(word).takeIf { it >= 0 }) { at -> indexOf(word, at + word.length).takeIf { it >= 0 } }
                .map { it until it + word.length }.toList()

        /** Where the names of [ACTS] stand in [lower]. */
        private fun actsIn(lower: String): List<IntRange> = ACTS.flatMap { lower.rangesOf(it) }.filter { act ->
            (act.first == 0 || lower[act.first - 1] in " ([;") && (act.last == lower.lastIndex || lower[act.last + 1] in " ,)];")
        }

        /** The length of the separator at [at], and what it says about the name behind it. */
        private fun separator(lower: String, at: Int): Pair<Int, Before>? {
            SEPARATORS.firstOrNull { (text, _) -> lower.startsWith(text, at) }?.let { (text, before) -> return text.length to before }
            if (lower[at] != ' ') return null
            val word = if (lower.startsWith(" (", at) || lower.startsWith(" [", at)) at + 2 else at + 1
            return FEATURING.firstOrNull { lower.startsWith(it, word) }?.let { word - at + it.length to Before.FEATURING }
        }

        /** Cuts [name] at everything but "&" and "+". */
        private fun parts(name: String): List<Part> {
            val lower = name.asciiLowercase()
            val acts = actsIn(lower)
            val out = ArrayList<Part>()
            var start = 0
            var before = Before.SURE
            var at = 0
            while (at < name.length) {
                // Only a small x stands between names, "TOMORROW X TOGETHER" is one.
                val found = if (acts.any { at in it } || name.startsWith(" X ", at)) null else separator(lower, at)
                if (found == null) {
                    at++
                    continue
                }
                out += Part(name.substring(start, at), before)
                at += found.first
                start = at
                before = found.second
            }
            out += Part(name.substring(start), before)
            return out.map { it.copy(text = withoutBracket(it.text.trim())) }.filter { it.text.isNotEmpty() }
        }

        /** What is left of "(feat. X)". */
        private fun withoutBracket(text: String): String = listOf('(' to ')', '[' to ']').fold(text) { rest, (open, close) ->
            if (rest.endsWith(close) && open !in rest) rest.dropLast(1).trimEnd() else rest
        }

        private fun isAddition(text: String): Boolean {
            val lower = text.trim().asciiLowercase()
            return lower in NEVER_ALONE || NEVER_FIRST.any { lower.startsWith(it) }
        }

        /** Cuts at every one of [words] that is not inside an act. */
        private fun cut(text: String, words: List<String>): List<String> {
            val lower = text.asciiLowercase()
            val acts = actsIn(lower)
            val out = ArrayList<String>()
            var start = 0
            for (word in words.flatMap { lower.rangesOf(it) }.filter { at -> acts.none { at.first in it } }.sortedBy { it.first }) {
                // "A & & B"
                if (word.first < start) continue
                out += text.substring(start, word.first).trim()
                start = word.last + 1
            }
            out += text.substring(start).trim()
            return out.filter { it.isNotEmpty() }
        }
    }
}
