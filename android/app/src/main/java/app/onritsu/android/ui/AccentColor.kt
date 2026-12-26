package app.onritsu.android.ui

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** The same accent rules as in the web app. Colors are opaque ARGB ints, mixing is linear in sRGB. */
object AccentColor {
    private const val GRID = 16
    private const val DEFAULT_DARK = 0xFF4CC9F0.toInt()
    private const val DEFAULT_LIGHT = 0xFF0284C7.toInt()
    private const val WHITE = 0xFFFFFFFF.toInt()
    private const val INK = 0xFF101828.toInt()
    private const val UP_DARK = 0xFF141821.toInt()
    private const val MIN_CONTRAST = 4.5
    private const val MIN_BRIGHTEST = 140.0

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

    /** The strongest of [colors], or null when all are black or white. */
    fun strongest(colors: IntArray): Int? {
        var best: Int? = null
        var bestScore = -1.0
        for (candidate in colors) {
            val r = red(candidate)
            val g = green(candidate)
            val b = blue(candidate)
            val high = max(r, max(g, b))
            val saturation = if (high == 0) 0.0 else (high - min(r, min(g, b))).toDouble() / high
            val luma = (0.299 * r + 0.587 * g + 0.114 * b) / 255
            if (luma <= 0.18 || luma >= 0.92) continue
            val score = saturation * 2 + 1 - abs(luma - 0.58)
            if (score > bestScore) {
                bestScore = score
                best = candidate
            }
        }
        return best?.let { brighten(it, MIN_BRIGHTEST) } ?: fromTheDark(colors)
    }

    /** The color of thin lines on black, whose average with the black around them is always dark. */
    private fun fromTheDark(colors: IntArray): Int? =
        colors.maxByOrNull(::amount)?.takeIf { amount(it) >= MIN_COLOR }?.let { brighten(it, 255.0) }

    private fun amount(color: Int): Int {
        val (r, g, b) = Triple(red(color), green(color), blue(color))
        return max(r, max(g, b)) - min(r, min(g, b))
    }

    private fun brighten(color: Int, atLeast: Double): Int {
        val boost = max(1.0, atLeast / max(1, max(red(color), max(green(color), blue(color)))))
        return rgb(
            min(255, (red(color) * boost).roundToInt()),
            min(255, (green(color) * boost).roundToInt()),
            min(255, (blue(color) * boost).roundToInt()),
        )
    }

    /** Moves [accent] towards the text color in steps of 5% until it can be read on the open menu entry. */
    fun readable(accent: Int, dark: Boolean): Int {
        val towards = if (dark) WHITE else INK
        return (0..20).asSequence()
            .map { step -> mix(accent, towards, step * 5 / 100.0) }
            .firstOrNull { contrast(it, openEntry(it, dark)) >= MIN_CONTRAST } ?: towards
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
