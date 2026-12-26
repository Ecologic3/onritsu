package app.onritsu.android.ui

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** The same accent rules as in the web app. Colors are opaque ARGB ints, mixing is linear in sRGB. */
object AccentColor {
    private const val GRID = 16
    private const val DEFAULT_DARK = 0xFF4CC9F0.toInt()
    private const val DEFAULT_LIGHT = 0xFF0284C7.toInt()
    private const val WHITE = 0xFFFFFFFF.toInt()
    private const val BLACK = 0xFF000000.toInt()
    private const val UP_DARK = 0xFF141821.toInt()
    private const val MIN_CONTRAST = 4.5

    /** Below this it is gray, or noise of the compression. */
    private const val MIN_COLOR = 16

    /** The color to use in a theme, made from the color of a cover or null without one. */
    fun forTheme(cover: Int?, dark: Boolean): Int =
        readable(cover ?: if (dark) DEFAULT_DARK else DEFAULT_LIGHT, dark)

    /** The average color of every cell when an image is divided into 16x16 cells. */
    fun shrink(pixels: IntArray, width: Int, height: Int): IntArray {
        fun edge(i: Int, size: Int) = i * size / GRID
        return IntArray(GRID * GRID) { cell ->
            val top = edge(cell / GRID, height)
            val bottom = max(top + 1, edge(cell / GRID + 1, height))
            val left = edge(cell % GRID, width)
            val right = max(left + 1, edge(cell % GRID + 1, width))
            var r = 0
            var g = 0
            var b = 0
            for (y in top until bottom) {
                for (x in left until right) {
                    val pixel = pixels[y * width + x]
                    r += red(pixel)
                    g += green(pixel)
                    b += blue(pixel)
                }
            }
            val count = ((bottom - top) * (right - left)).toDouble()
            rgb(floor(r / count + 0.5).toInt(), floor(g / count + 0.5).toInt(), floor(b / count + 0.5).toInt())
        }
    }

    /** The strongest shade of the main color of [colors]. Null when all of it is black or white. */
    fun strongest(colors: IntArray): Int? {
        val main = mainHue(colors)
        if (main == null) return colors.maxByOrNull(::strength)?.takeIf { strength(it) >= 0 }?.let { brighten(it, 140) }
        val shades = colors.filter { isNear(it, main, 12) }.ifEmpty { colors.filter { isNear(it, main, 25) } }
        val best = shades.maxBy(::strength)
        // Thin lines on black: their average with the black around them is always dark.
        return if (strength(best) < 0) brighten(shades.maxBy(::amount), 255) else brighten(best, 140)
    }

    private fun highest(color: Int) = max(red(color), max(green(color), blue(color)))

    private fun amount(color: Int) = highest(color) - min(red(color), min(green(color), blue(color)))

    /** The place of a color on the color wheel, in degrees. */
    private fun hue(color: Int): Double {
        val (r, g, b) = Triple(red(color), green(color), blue(color))
        val range = amount(color).toDouble()
        return when {
            range == 0.0 -> 0.0
            highest(color) == r -> 60 * (((g - b) / range + 6) % 6)
            highest(color) == g -> 60 * ((b - r) / range + 2)
            else -> 60 * ((r - g) / range + 4)
        }
    }

    private fun isNear(color: Int, place: Int, degrees: Int): Boolean {
        val distance = abs(hue(color) - place)
        return amount(color) >= MIN_COLOR && min(distance, 360 - distance) <= degrees
    }

    /** The place on the color wheel with the most color of a cover, or null when it is black and white. */
    private fun mainHue(colors: IntArray): Int? {
        val wheel = DoubleArray(36)
        for (color in colors) {
            if (amount(color) < MIN_COLOR) continue
            val share = amount(color) / 255.0
            // A strong color counts more than a pale one on a larger area.
            wheel[(hue(color) / 10).toInt() % 36] += share * sqrt(sqrt(share))
        }
        val weights = intArrayOf(1, 2, 3, 2, 1)
        val around = wheel.indices.map { i -> weights.indices.fold(0.0) { sum, k -> sum + weights[k] * wheel[(i + k + 34) % 36] } }
        val most = around.max()
        return if (most == 0.0) null else around.indexOf(most) * 10 + 5
    }

    /** High for strong colors that are neither very dark nor very bright, which have -1. */
    private fun strength(color: Int): Double {
        val saturation = if (highest(color) == 0) 0.0 else amount(color).toDouble() / highest(color)
        val luma = (0.299 * red(color) + 0.587 * green(color) + 0.114 * blue(color)) / 255
        return if (luma > 0.18 && luma < 0.92) saturation * 2 + 1 - abs(luma - 0.58) else -1.0
    }

    private fun brighten(color: Int, atLeast: Int): Int = scale(color, max(1.0, atLeast.toDouble() / max(1, highest(color))))

    private fun scale(color: Int, factor: Double): Int {
        fun channel(c: Int) = min(255, floor(c * factor + 0.5).toInt())
        return rgb(channel(red(color)), channel(green(color)), channel(blue(color)))
    }

    /**
     * Makes the color brighter (light theme: darker) until text in it is readable. It keeps its strength,
     * and gets white only when it cannot be brighter without.
     */
    fun readable(accent: Int, dark: Boolean): Int {
        val full = 255.0 / max(1, highest(accent))
        return (0 until 40).asSequence()
            .map { step ->
                if (!dark) scale(accent, 1 - step / 40.0)
                else mix(scale(accent, 1 + (full - 1) * (min(step, 20) / 20.0)), WHITE, max(0, step - 20) / 20.0)
            }
            .firstOrNull { contrast(it, openEntry(it, dark)) >= MIN_CONTRAST } ?: if (dark) WHITE else BLACK
    }

    /** The background of the open menu entry, which has the accent in it twice. */
    private fun openEntry(accent: Int, dark: Boolean): Int =
        mix(mix(if (dark) UP_DARK else WHITE, accent, 0.08), accent, 0.20)

    fun mix(from: Int, to: Int, amount: Double): Int {
        fun channel(a: Int, b: Int) = floor(a + (b - a) * amount + 0.5).toInt()
        return rgb(
            channel(red(from), red(to)),
            channel(green(from), green(to)),
            channel(blue(from), blue(to)),
        )
    }

    fun contrast(a: Int, b: Int): Double {
        val first = luminance(a)
        val second = luminance(b)
        return (max(first, second) + 0.05) / (min(first, second) + 0.05)
    }

    private fun luminance(color: Int): Double {
        fun linear(channel: Int): Double {
            val c = channel / 255.0
            return if (c <= 0.04045) c / 12.92 else ((c + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linear(red(color)) + 0.7152 * linear(green(color)) + 0.0722 * linear(blue(color))
    }

    private fun red(color: Int) = color shr 16 and 0xFF
    private fun green(color: Int) = color shr 8 and 0xFF
    private fun blue(color: Int) = color and 0xFF
    private fun rgb(r: Int, g: Int, b: Int) = 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
}
