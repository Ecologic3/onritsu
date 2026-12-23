package app.onritsu.android.data.local

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tan

/**
 * Integrated loudness and true peak after ITU-R BS.1770-4 / EBU R128: K-weighting, 400 ms blocks
 * every 100 ms, gated at -70 LUFS and 10 LU below the first average. Matches ffmpeg's `ebur128`,
 * which the server uses.
 */
class LoudnessMeter(
    private val sampleRate: Int,
    private val channelWeights: DoubleArray,
) {
    data class Result(val integratedLufs: Double, val truePeakDb: Double)

    private val channels = channelWeights.size
    private val filters = Array(channels) { KWeighting(sampleRate) }
    private val peaks = Array(channels) { TruePeak(oversamplingFor(sampleRate)) }

    private val stepFrames = max(1, sampleRate / 10)
    private var framesInStep = 0
    private var stepEnergy = 0.0
    private val lastSteps = DoubleArray(STEPS_PER_BLOCK)
    private var stepCount = 0
    private var blocks = DoubleArray(1024)
    private var blockCount = 0

    /** [samples] holds [frames] interleaved frames in the range -1..1. */
    fun add(samples: FloatArray, frames: Int) {
        var index = 0
        repeat(frames) {
            for (channel in 0 until channels) {
                val x = samples[index++].toDouble()
                peaks[channel].add(x)
                val weight = channelWeights[channel]
                if (weight > 0.0) {
                    val y = filters[channel].filter(x)
                    stepEnergy += weight * y * y
                }
            }
            if (++framesInStep == stepFrames) finishStep()
        }
    }

    private fun finishStep() {
        lastSteps[stepCount % STEPS_PER_BLOCK] = stepEnergy
        stepCount++
        stepEnergy = 0.0
        framesInStep = 0
        if (stepCount < STEPS_PER_BLOCK) return
        if (blockCount == blocks.size) blocks = blocks.copyOf(blocks.size * 2)
        blocks[blockCount++] = lastSteps.sum() / (STEPS_PER_BLOCK * stepFrames)
    }

    /** Null when nothing is louder than the absolute gate, as with silence or a very short file. */
    fun result(): Result? {
        val absoluteGate = energyOf(-70.0)
        val firstAverage = averageAbove(absoluteGate) ?: return null
        val relativeGate = energyOf(loudnessOf(firstAverage) - 10.0)
        val average = averageAbove(max(absoluteGate, relativeGate)) ?: return null
        val peak = peaks.maxOf { it.value }
        if (peak <= 0.0) return null
        return Result(loudnessOf(average), 20.0 * log10(peak))
    }

    private fun averageAbove(gate: Double): Double? {
        var sum = 0.0
        var count = 0
        for (i in 0 until blockCount) {
            if (blocks[i] > gate) {
                sum += blocks[i]
                count++
            }
        }
        return if (count == 0) null else sum / count
    }

    private fun loudnessOf(energy: Double) = -0.691 + 10.0 * log10(energy)

    private fun energyOf(loudness: Double) = 10.0.pow((loudness + 0.691) / 10.0)

    /** The two filter stages of BS.1770, derived for any sample rate. */
    private class KWeighting(sampleRate: Int) {
        private val shelf: Biquad
        private val highPass: Biquad

        init {
            val shelfK = tan(PI * 1681.974450955533 / sampleRate)
            val shelfQ = 0.7071752369554196
            val vh = 10.0.pow(3.999843853973347 / 20.0)
            val vb = vh.pow(0.4996667741545416)
            val a0 = 1.0 + shelfK / shelfQ + shelfK * shelfK
            shelf = Biquad(
                b0 = (vh + vb * shelfK / shelfQ + shelfK * shelfK) / a0,
                b1 = 2.0 * (shelfK * shelfK - vh) / a0,
                b2 = (vh - vb * shelfK / shelfQ + shelfK * shelfK) / a0,
                a1 = 2.0 * (shelfK * shelfK - 1.0) / a0,
                a2 = (1.0 - shelfK / shelfQ + shelfK * shelfK) / a0,
            )
            val passK = tan(PI * 38.13547087602444 / sampleRate)
            val passQ = 0.5003270373238773
            val c0 = 1.0 + passK / passQ + passK * passK
            highPass = Biquad(
                b0 = 1.0,
                b1 = -2.0,
                b2 = 1.0,
                a1 = 2.0 * (passK * passK - 1.0) / c0,
                a2 = (1.0 - passK / passQ + passK * passK) / c0,
            )
        }

        fun filter(x: Double): Double = highPass.filter(shelf.filter(x))
    }

    private class Biquad(
        private val b0: Double,
        private val b1: Double,
        private val b2: Double,
        private val a1: Double,
        private val a2: Double,
    ) {
        private var z1 = 0.0
        private var z2 = 0.0

        fun filter(x: Double): Double {
            val y = b0 * x + z1
            z1 = b1 * x - a1 * y + z2
            z2 = b2 * x - a2 * y
            // Denormal numbers after the end of a sound would slow the filter down a lot.
            if (abs(z1) < 1e-25) z1 = 0.0
            if (abs(z2) < 1e-25) z2 = 0.0
            return y
        }
    }

    /** Peak between the samples, found by interpolating with a windowed sinc. */
    private class TruePeak(private val factor: Int) {
        private val phases: Array<DoubleArray> = Array(factor - 1) { phase -> interpolator(phase + 1, factor) }
        private val history = DoubleArray(TAPS * 2)
        private var at = 0
        var value = 0.0
            private set

        fun add(x: Double) {
            if (abs(x) > value) value = abs(x)
            at = if (at == 0) TAPS - 1 else at - 1
            history[at] = x
            history[at + TAPS] = x
            for (phase in phases) {
                var sum = 0.0
                for (tap in 0 until TAPS) sum += phase[tap] * history[at + tap]
                if (abs(sum) > value) value = abs(sum)
            }
        }

        private fun interpolator(phase: Int, factor: Int): DoubleArray {
            val offset = phase.toDouble() / factor
            val taps = DoubleArray(TAPS) { tap ->
                val t = tap - (TAPS / 2 - 1) - offset
                val sinc = if (abs(t) < 1e-9) 1.0 else sin(PI * t) / (PI * t)
                sinc * (0.5 + 0.5 * cos(PI * t / (TAPS / 2)))
            }
            val gain = taps.sum()
            return DoubleArray(TAPS) { taps[it] / gain }
        }
    }

    companion object {
        private const val STEPS_PER_BLOCK = 4
        private const val TAPS = 16

        private fun oversamplingFor(sampleRate: Int): Int = when {
            sampleRate < 96_000 -> 4
            sampleRate < 192_000 -> 2
            else -> 1
        }

        /** Weights in Android's channel order: the bass channel is left out, surround counts more. */
        fun weightsFor(channelCount: Int): DoubleArray = when (channelCount) {
            4 -> doubleArrayOf(1.0, 1.0, SURROUND, SURROUND)
            5 -> doubleArrayOf(1.0, 1.0, 1.0, SURROUND, SURROUND)
            6 -> doubleArrayOf(1.0, 1.0, 1.0, 0.0, SURROUND, SURROUND)
            8 -> doubleArrayOf(1.0, 1.0, 1.0, 0.0, SURROUND, SURROUND, SURROUND, SURROUND)
            else -> DoubleArray(channelCount) { 1.0 }
        }

        private const val SURROUND = 1.41
    }
}
