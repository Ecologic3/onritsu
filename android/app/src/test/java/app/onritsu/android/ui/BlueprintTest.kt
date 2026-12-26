package app.onritsu.android.ui

import app.onritsu.android.data.Artists
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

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
