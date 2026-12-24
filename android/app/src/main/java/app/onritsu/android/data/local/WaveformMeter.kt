package app.onritsu.android.data.local

import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The heights of the seek bar, made from the decoded samples like on the server: the RMS of 120
 * equal parts of the song, stretched between its quiet and its loud parts.
 */
class WaveformMeter(private val channels: Int) {
    private val energies = DoubleArray(MAX_WINDOWS)
    private val counts = LongArray(MAX_WINDOWS)
    private var windows = 0
    private var windowSize = 64L
    private var energy = 0.0
    private var count = 0L

    /** [samples] holds [frames] interleaved frames in the range -1..1. */
    fun add(samples: FloatArray, frames: Int) {
        var index = 0
        repeat(frames) {
            var sum = 0.0
            for (channel in 0 until channels) sum += samples[index++]
            val mono = sum / channels
            energy += mono * mono
            if (++count == windowSize) {
                finishWindow()
                if (windows == MAX_WINDOWS) mergePairs()
            }
        }
    }

    private fun finishWindow() {
        energies[windows] = energy
        counts[windows++] = count
        energy = 0.0
        count = 0L
    }

    /** Keeps the memory small however long the song is. */
    private fun mergePairs() {
        windows /= 2
        for (i in 0 until windows) {
            energies[i] = energies[2 * i] + energies[2 * i + 1]
            counts[i] = counts[2 * i] + counts[2 * i + 1]
        }
        windowSize *= 2
    }

    /** [BUCKETS] values from 1 to 255, or null without any samples. */
    fun result(): ByteArray? {
        if (count > 0L) finishWindow()
        val total = counts.take(windows).sum()
        if (total == 0L) return null
        val sums = DoubleArray(BUCKETS)
        val sizes = LongArray(BUCKETS)
        var offset = 0L
        for (i in 0 until windows) {
            val bucket = ((offset + counts[i] / 2) * BUCKETS / total).toInt().coerceAtMost(BUCKETS - 1)
            sums[bucket] += energies[i]
            sizes[bucket] += counts[i]
            offset += counts[i]
        }
        return normalize(DoubleArray(BUCKETS) { if (sizes[it] == 0L) 0.0 else sqrt(sums[it] / sizes[it]) })
    }

    companion object {
        const val BUCKETS = 120
        private const val MAX_WINDOWS = 4_800

        private fun normalize(rms: DoubleArray): ByteArray {
            val sorted = rms.sortedArray()
            val low = sorted[(BUCKETS * 0.05).toInt()]
            val high = sorted[(BUCKETS * 0.98).toInt()]
            val span = (high - low).coerceAtLeast(1e-6)
            return ByteArray(BUCKETS) { i ->
                val height = if (high < 1e-5) 0.1 else 0.08 + 0.92 * ((rms[i] - low) / span).coerceIn(0.0, 1.0)
                (height * 255.0).roundToInt().coerceIn(1, 255).toByte()
            }
        }
    }
}
