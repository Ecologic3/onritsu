package app.onritsu.android.data.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WaveformMeterTest {
    private fun heights(channels: Int, frames: Int, sample: (frame: Int, channel: Int) -> Float): List<Int> {
        val meter = WaveformMeter(channels)
        val piece = 1_153
        for (from in 0 until frames step piece) {
            val count = minOf(piece, frames - from)
            meter.add(FloatArray(count * channels) { sample(from + it / channels, it % channels) }, count)
        }
        return meter.result()!!.map { it.toInt() and 0xFF }
    }

    /** The values come from `normalize_waveform_rms` of the server, for parts with an RMS of 0/120 to 119/120. */
    @Test
    fun stretchesTheLoudnessOfEveryPartLikeTheServer() {
        val heights = heights(channels = 1, frames = 120 * 640) { frame, _ -> frame / 640 / 120f }
        assertEquals(120, heights.size)
        assertEquals(List(7) { 20 }, heights.take(7))
        assertEquals(135, heights[60])
        assertEquals(listOf(253, 255, 255, 255), heights.takeLast(4))
    }

    @Test
    fun quietAndLoudPartsShowInLongSongs() {
        val frames = 3_000_000
        val heights = heights(channels = 2, frames = frames) { frame, _ ->
            val level = if (frame < frames / 2) 0.05f else 0.5f
            if (frame % 2 == 0) level else -level
        }
        assertTrue(heights.take(59).all { it == 20 })
        assertTrue(heights.takeLast(59).all { it == 255 })
    }

    @Test
    fun silenceIsLowAndEvenAndNoSamplesAreNothing() {
        assertEquals(List(120) { 26 }, heights(channels = 2, frames = 100_000) { _, _ -> 0f })
        assertNull(WaveformMeter(2).result())
    }
}
