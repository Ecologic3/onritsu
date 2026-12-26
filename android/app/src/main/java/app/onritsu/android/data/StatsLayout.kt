package app.onritsu.android.data

import app.onritsu.android.data.api.DayPlaysDto
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.Month
import java.time.format.TextStyle
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** A song by its place in the list of tracks. */
data class SongPlays(val track: Int, val plays: Long, val listenedMs: Long = 0L)

/** [track] is null for the songs that would be too small to see. */
data class Tile(val track: Int?, val plays: Long, val x: Double, val y: Double, val w: Double, val h: Double)

class Wall(val height: Int, val tiles: List<Tile>)

enum class PeriodUnit { DAY, WEEK, MONTH, YEAR }

data class Period(
    /** Under the bar: "21", "21 Dec", "Dec" or "2026". */
    val label: String,
    /** Over the songs: "21 Dec", "21 to 27 Dec", "December 2026" or "2026". */
    val name: String,
    val songs: List<SongPlays>,
) {
    val plays = songs.sumOf { it.plays }
    val listenedMs = songs.sumOf { it.listenedMs }
}

data class PlayRecord(val day: String, val plays: Long, val track: Int? = null)

/** How the Stats page arranges plays. `stats.ts` of the web app does the same, and `stats.vectors.json` keeps the two alike. */
object StatsLayout {
    /** A tile with less than this many square dp is too small to see. */
    private const val MIN_TILE = 90.0
    private const val MAX_BARS = 12L
    private const val REST = -1

    /** Fills an area with tiles as square as possible, each as large as its share of the plays. */
    fun tiles(songs: List<SongPlays>, width: Double, height: Double): List<Tile> {
        val tiles = ArrayList<Tile>(songs.size)
        var x = 0.0
        var y = 0.0
        var w = width
        var h = height
        var left = songs.sumOf { it.plays }
        var from = 0
        while (from < songs.size && left > 0) {
            val perPlay = w * h / left
            val side = min(w, h)
            var to = from
            var plays = 0L
            var worst = Double.POSITIVE_INFINITY
            // One more song in the row, as long as that makes its tiles more square.
            while (to < songs.size) {
                val next = plays + songs[to].plays
                val depth = next * perPlay / side
                var ratio = 1.0
                for (i in from..to) {
                    val length = songs[i].plays * perPlay / depth
                    ratio = max(ratio, max(depth / length, length / depth))
                }
                if (ratio > worst) break
                worst = ratio
                plays = next
                to += 1
            }
            val depth = plays * perPlay / side
            var at = 0.0
            for (song in songs.subList(from, to)) {
                val length = song.plays * perPlay / depth
                tiles += if (w >= h) Tile(song.track, song.plays, x, y + at, depth, length) else Tile(song.track, song.plays, x + at, y, length, depth)
                at += length
            }
            from = to
            if (w >= h) {
                x += depth
                w -= depth
            } else {
                y += depth
                h -= depth
            }
            left -= plays
        }
        return tiles
    }

    /** The tiles of a bar. Songs too small to see share one tile at its end. */
    fun bar(songs: List<SongPlays>, width: Double, height: Double): List<Tile> {
        val all = songs.sumOf { it.plays }
        val shown = songs.filter { it.plays.toDouble() / all * width * height >= MIN_TILE }
        val rest = all - shown.sumOf { it.plays }
        if (rest == 0L) return tiles(shown, width, height)
        return tiles(shown + SongPlays(REST, rest), width, height).map { if (it.track == REST) it.copy(track = null) else it }
    }

    /** A wall 100 wide, as high as it takes to cut the least off the covers. */
    fun wall(songs: List<SongPlays>): Wall {
        var best = Wall(0, emptyList())
        var least = Double.POSITIVE_INFINITY
        if (songs.isEmpty()) return best
        for (height in min(90, 30 + 15 * songs.size)..min(140, 50 + 15 * songs.size) step 2) {
            val tiles = tiles(songs, 100.0, height.toDouble())
            val cut = tiles.sumOf { it.w * it.h * abs(ln(it.w / it.h)) } / height
            // Not for a difference that is only a rounding error.
            if (cut < least - 1e-6) {
                least = cut
                best = Wall(height, tiles)
            }
        }
        return best
    }

    /** One bar for each day, or for longer periods when there would be too many. */
    fun periods(days: List<DayPlaysDto>, range: String, today: LocalDate): Pair<PeriodUnit, List<Period>> {
        if (days.isEmpty()) return PeriodUnit.DAY to emptyList()
        val oldest = LocalDate.parse(days.first().day)
        val last = maxOf(today, LocalDate.parse(days.last().day))
        val first = if (range == "week") minOf(today.minusDays(6), oldest) else oldest
        val unit = PeriodUnit.entries.first { it == PeriodUnit.YEAR || startOf(it, first, MAX_BARS) > last }
        val starts = generateSequence(startOf(unit, first)) { startOf(unit, it, 1) }.takeWhile { it <= last }.toList()

        val sums = starts.map { HashMap<Int, SongPlays>() }
        for (day in days) {
            val date = LocalDate.parse(day.day)
            val sum = sums[starts.indexOfLast { it <= date }]
            for (song in day.songs) {
                sum.merge(song.track, song) { a, b -> SongPlays(a.track, a.plays + b.plays, a.listenedMs + b.listenedMs) }
            }
        }
        return unit to starts.mapIndexed { i, start ->
            val (label, name) = names(unit, start, today)
            Period(label, name, sums[i].values.sortedWith(compareByDescending<SongPlays> { it.plays }.thenBy { it.track }))
        }
    }

    /** The song played most often in one day, and the day with the most plays. */
    fun records(days: List<DayPlaysDto>): Pair<PlayRecord?, PlayRecord?> {
        val repeat = days.flatMap { day -> day.songs.map { PlayRecord(day.day, it.plays, it.track) } }.maxByOrNull { it.plays }
        return repeat to days.map { day -> PlayRecord(day.day, day.songs.sumOf { it.plays }) }.maxByOrNull { it.plays }
    }

    /** "26 Dec", with the year when it is not the one of [today]. */
    fun dayName(day: LocalDate, today: LocalDate): String {
        val name = "${day.dayOfMonth} ${day.month.short}"
        return if (day.year == today.year) name else "$name ${day.year}"
    }

    /** Null for all time. Ranges are whole days, like on the server. */
    fun firstDay(range: String, today: LocalDate): LocalDate? = when (range) {
        "week" -> today.minusDays(6)
        "month" -> startOf(PeriodUnit.WEEK, today, -4)
        "year" -> startOf(PeriodUnit.MONTH, today, -11)
        else -> null
    }

    private fun startOf(unit: PeriodUnit, day: LocalDate, steps: Long = 0): LocalDate = when (unit) {
        PeriodUnit.DAY -> day.plusDays(steps)
        PeriodUnit.WEEK -> day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).plusWeeks(steps)
        PeriodUnit.MONTH -> day.withDayOfMonth(1).plusMonths(steps)
        PeriodUnit.YEAR -> day.withDayOfYear(1).plusYears(steps)
    }

    private fun names(unit: PeriodUnit, start: LocalDate, today: LocalDate): Pair<String, String> = when (unit) {
        PeriodUnit.DAY -> "${start.dayOfMonth}" to dayName(start, today)
        PeriodUnit.WEEK -> {
            val end = start.plusDays(6)
            val first = if (end.month == start.month) "${start.dayOfMonth}" else dayName(start, if (end.year == start.year) start else today)
            "${start.dayOfMonth} ${start.month.short}" to "$first to ${dayName(end, today)}"
        }
        PeriodUnit.MONTH -> start.month.short to "${start.month.getDisplayName(TextStyle.FULL, Locale.ENGLISH)} ${start.year}"
        PeriodUnit.YEAR -> "${start.year}" to "${start.year}"
    }

    private val Month.short: String get() = getDisplayName(TextStyle.FULL, Locale.ENGLISH).take(3)
}
