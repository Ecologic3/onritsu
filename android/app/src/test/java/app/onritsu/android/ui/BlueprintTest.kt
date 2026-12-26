package app.onritsu.android.ui

import app.onritsu.android.data.Artists
import app.onritsu.android.data.PlayRecord
import app.onritsu.android.data.SongPlays
import app.onritsu.android.data.StatsLayout
import app.onritsu.android.data.Tile
import app.onritsu.android.data.api.DayPlaysDto
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.time.LocalDate

/** Compares icons and colors with the files of the web app. */
class BlueprintTest {
    private fun web(name: String) = Json.parseToJsonElement(File("../../web/src/lib/$name").readText())

    private fun color(hex: String): Int = (0xFF000000L or hex.removePrefix("#").toLong(16)).toInt()

    @Test
    fun iconsAreTheSameAsOnTheWeb() {
        val icons = web("icons.json").jsonObject.mapValues { (_, icon) ->
            icon.jsonObject["stroke"]?.jsonPrimitive?.content to icon.jsonObject["fill"]?.jsonPrimitive?.content
        }
        assertEquals(icons, Glyph.entries.associate { it.name.lowercase() to (it.stroke to it.fill) })
        Glyph.entries.forEach { assertEquals(24f, it.vector.viewportWidth, 0f) }
    }

    @Test
    fun iconsInTheCarAreTheSameAsInTheApp() {
        val files = File("src/main/res/drawable").listFiles { file -> file.name.startsWith("ic_car_") }!!
        assertEquals(11, files.size)
        for (file in files) {
            val glyph = Glyph.valueOf(file.nameWithoutExtension.removePrefix("ic_car_").uppercase())
            assertEquals(glyph.stroke, Regex("pathData=\"([^\"]+)\"").find(file.readText())!!.groupValues[1])
        }
    }

    @Test
    fun readableAccentsAreTheSameAsOnTheWeb() {
        for (vector in web("accent.vectors.json").jsonArray) {
            val (accent, dark, light) = listOf("accent", "dark", "light").map { color(vector.jsonObject[it]!!.jsonPrimitive.content) }
            assertEquals(dark, AccentColor.readable(accent, dark = true))
            assertEquals(light, AccentColor.readable(accent, dark = false))
        }
    }

    @Test
    fun statsAreArrangedLikeOnTheWeb() {
        val vectors = web("stats.vectors.json").jsonObject
        fun plays(vector: JsonElement) = vector.jsonObject["plays"]!!.jsonArray.mapIndexed { i, plays -> SongPlays(i, plays.jsonPrimitive.long) }
        fun check(vector: JsonElement, tiles: List<Tile>) {
            val expected = vector.jsonObject["tiles"]!!.jsonArray.map { it.jsonArray }
            assertEquals(expected.map { it[0].jsonPrimitive.intOrNull to it[1].jsonPrimitive.long }, tiles.map { it.track to it.plays })
            for ((tile, numbers) in tiles.zip(expected)) {
                listOf(tile.x, tile.y, tile.w, tile.h).forEachIndexed { i, own -> assertEquals(numbers[i + 2].jsonPrimitive.double, own, 0.001) }
            }
        }
        for (vector in vectors["bars"]!!.jsonArray) {
            val (width, height) = listOf("width", "height").map { vector.jsonObject[it]!!.jsonPrimitive.double }
            check(vector, StatsLayout.bar(plays(vector), width, height))
        }
        for (vector in vectors["walls"]!!.jsonArray) {
            val wall = StatsLayout.wall(plays(vector))
            assertEquals(vector.jsonObject["height"]!!.jsonPrimitive.int, wall.height)
            check(vector, wall.tiles)
        }
        for (vector in vectors["periods"]!!.jsonArray.map { it.jsonObject }) {
            val days = Json.decodeFromJsonElement<List<DayPlaysDto>>(vector["days"]!!)
            val (unit, periods) = StatsLayout.periods(days, vector["range"]!!.jsonPrimitive.content, LocalDate.parse(vector["today"]!!.jsonPrimitive.content))
            assertEquals(vector["unit"]!!.jsonPrimitive.content, unit.name.lowercase())
            val expected = vector["periods"]!!.jsonArray.map { it.jsonObject }
            assertEquals(expected.map { it["label"]!!.jsonPrimitive.content to it["name"]!!.jsonPrimitive.content }, periods.map { it.label to it.name })
            assertEquals(expected.map { it["plays"]!!.jsonPrimitive.long to it["listenedMs"]!!.jsonPrimitive.long }, periods.map { it.plays to it.listenedMs })
            assertEquals(
                expected.map { period -> period["songs"]!!.jsonArray.map { song -> song.jsonArray.map { it.jsonPrimitive.long } } },
                periods.map { period -> period.songs.map { listOf(it.track.toLong(), it.plays, it.listenedMs) } },
            )
            val (repeat, busiest) = StatsLayout.records(days)
            val records = vector["records"]!!.jsonObject
            fun record(name: String) = (records[name] as? JsonObject)?.let {
                PlayRecord(it["day"]!!.jsonPrimitive.content, it["plays"]!!.jsonPrimitive.long, it["track"]?.jsonPrimitive?.int)
            }
            assertEquals(record("repeat") to record("busiest"), repeat to busiest)
        }
    }

    @Test
    fun artistsAreTheSameAsOnTheServer() {
        for (vector in web("artists.vectors.json").jsonArray) {
            val artists = Artists(vector.jsonObject["songs"]!!.jsonObject.mapValues { it.value.jsonPrimitive.int })
            for ((name, expected) in vector.jsonObject["artists"]!!.jsonObject) {
                assertEquals(name, expected.jsonArray.map { it.jsonPrimitive.content }, artists.namesOf(name))
            }
        }
        for (name in listOf("", " ", ";", " & ", ", ", "feat.", "(feat. )", "& &", "A & & B", "é feat. ü × 漢字", ";;; / / x x ,, ")) {
            assertEquals(name, Artists(mapOf(name to 1)).namesOf(name).map { it.trim() }, Artists(mapOf(name to 1)).namesOf(name))
        }
    }

    @Test
    fun theAccentIsTheStrongestColorOfTheCover() {
        val grey = color("#808080")
        val cover = IntArray(256) { grey }
        cover[7] = color("#8bc34a")
        cover[9] = color("#000033")
        assertEquals(color("#8bc34a"), AccentColor.strongest(cover))
        // Dark colors are made brighter.
        assertEquals(color("#8c3535"), AccentColor.strongest(intArrayOf(color("#692828"))))
        assertNull(AccentColor.strongest(intArrayOf(color("#000000"), color("#ffffff"))))
    }

    @Test
    fun theMainColorOfACoverIsTheSameAsOnTheWeb() {
        for (vector in web("cover.vectors.json").jsonArray) {
            val colors = vector.jsonObject["colors"]!!.jsonArray.map { color(it.jsonPrimitive.content) }.toIntArray()
            assertEquals(vector.jsonObject["accent"]!!.jsonPrimitive.contentOrNull?.let(::color), AccentColor.strongest(colors))
        }
    }

    @Test
    fun aCoverIsAveragedOver16x16Cells() {
        val (width, height) = 50 to 40
        val cover = IntArray(width * height) { i ->
            val (x, y) = i % width to i / width
            (x * 5 % 256 shl 16) or (y * 6 % 256 shl 8) or (x * y % 256)
        }
        val cells = AccentColor.shrink(cover, width, height)
        assertEquals(256, cells.size)
        assertEquals(listOf("#050301", "#415dca", "#eee478").map(::color), listOf(0, 100, 255).map { cells[it] })
        assertEquals(color("#ee128f"), AccentColor.strongest(cells))
        // An image smaller than the cells repeats its pixels.
        assertEquals(setOf(color("#102030")), AccentColor.shrink(intArrayOf(color("#102030")), 1, 1).toSet())
    }

    @Test
    fun theDefaultAccentIsReadableToo() {
        assertEquals(color("#4cc9f0"), AccentColor.forTheme(null, dark = true))
        assertEquals(color("#015c8b"), AccentColor.forTheme(null, dark = false))
    }
}
