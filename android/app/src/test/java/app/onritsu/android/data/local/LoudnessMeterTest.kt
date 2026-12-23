package app.onritsu.android.data.local

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin

/** Signals and expected values from EBU Tech 3341, "EBU Mode" minimum requirements. */
class LoudnessMeterTest {
    private fun LoudnessMeter.addSine(
        dbfs: Double,
        seconds: Double,
        rate: Int = 48_000,
        channels: Int = 2,
        hz: Double = 1_000.0,
        phase: Double = 0.0,
        channelLevel: (Int) -> Double = { 1.0 },
    ): LoudnessMeter {
        val amplitude = 10.0.pow(dbfs / 20.0)
        val frames = (seconds * rate).toInt()
        val samples = FloatArray(frames * channels) { i ->
            val x = amplitude * sin(2.0 * PI * hz * (i / channels) / rate + phase)
            (x * channelLevel(i % channels)).toFloat()
        }
        // In uneven pieces, as a decoder delivers them.
        var at = 0
        while (at < frames) {
            val count = minOf(1_153, frames - at)
            add(samples.copyOfRange(at * channels, (at + count) * channels), count)
            at += count
        }
        return this
    }

    private fun meter(rate: Int = 48_000, channels: Int = 2) = LoudnessMeter(rate, LoudnessMeter.weightsFor(channels))

    private fun LoudnessMeter.lufs() = result()!!.integratedLufs

    @Test
    fun aStereoSineReadsItsOwnLevel() {
        assertEquals(-23.0, meter().addSine(-23.0, 20.0).lufs(), 0.1)
        assertEquals(-33.0, meter().addSine(-33.0, 20.0).lufs(), 0.1)
    }

    @Test
    fun theSampleRateDoesNotMatter() {
        for (rate in listOf(8_000, 22_050, 44_100, 96_000, 192_000)) {
            assertEquals("$rate Hz", -23.0, meter(rate).addSine(-23.0, 5.0, rate).lufs(), 0.1)
        }
    }

    @Test
    fun oneChannelIsThreeDecibelsQuieter() {
        assertEquals(-26.0, meter(channels = 1).addSine(-23.0, 5.0, channels = 1).lufs(), 0.1)
    }

    @Test
    fun quietPartsAreGatedOut() {
        val loudness = meter().addSine(-36.0, 10.0).addSine(-23.0, 60.0).addSine(-36.0, 10.0).lufs()
        assertEquals(-23.0, loudness, 0.1)
        val withNearSilence = meter()
            .addSine(-72.0, 10.0).addSine(-36.0, 10.0).addSine(-23.0, 60.0).addSine(-36.0, 10.0).addSine(-72.0, 10.0)
        assertEquals(-23.0, withNearSilence.lufs(), 0.1)
    }

    @Test
    fun surroundCountsMoreAndTheBassChannelNotAtAll() {
        val levels = doubleArrayOf(-28.0, -28.0, -24.0, 0.0, -30.0, -30.0).map { 10.0.pow(it / 20.0) }
        val loudness = meter(channels = 6).addSine(0.0, 20.0, channels = 6) { levels[it] }.lufs()
        assertEquals(-23.0, loudness, 0.1)
    }

    @Test
    fun findsPeaksBetweenTheSamples() {
        // Every sample of this sine is 3 dB below its real peak.
        val peak = meter().addSine(-6.0, 1.0, hz = 12_000.0, phase = PI / 4.0).result()!!.truePeakDb
        assertEquals(-6.0, peak, 0.3)
        assertEquals(-6.0, meter().addSine(-6.0, 1.0).result()!!.truePeakDb, 0.1)
    }

    @Test
    fun silenceAndVeryShortFilesHaveNoLoudness() {
        assertNull(meter().result())
        assertNull(meter().addSine(-200.0, 5.0).result())
        assertNull(meter().addSine(-10.0, 0.2).result())
        assertNotNull(meter().addSine(-10.0, 0.5).result())
    }

    @Test
    fun readsEveryCommonSampleFormat() {
        fun read(encoding: Int, bytes: ByteBuffer): FloatArray {
            bytes.flip()
            var out = FloatArray(0)
            val count = PcmSamples.read(bytes, encoding, out) { size -> FloatArray(size).also { out = it } }
            return out.copyOf(count)
        }

        fun buffer() = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        val expected = floatArrayOf(-1f, 0f, 0.5f)
        assertArrayEquals(expected, read(PcmSamples.PCM_8BIT, buffer().put(0).put(128.toByte()).put(192.toByte())), 0f)
        assertArrayEquals(
            expected,
            read(PcmSamples.PCM_16BIT, buffer().putShort(Short.MIN_VALUE).putShort(0).putShort(16_384)),
            0f,
        )
        val packed = buffer().put(byteArrayOf(0, 0, 0x80.toByte(), 0, 0, 0, 0, 0, 0x40))
        assertArrayEquals(expected, read(PcmSamples.PCM_24BIT_PACKED, packed), 0f)
        assertArrayEquals(
            expected,
            read(PcmSamples.PCM_32BIT, buffer().putInt(Int.MIN_VALUE).putInt(0).putInt(1 shl 30)),
            0f,
        )
        assertArrayEquals(expected, read(PcmSamples.PCM_FLOAT, buffer().putFloat(-1f).putFloat(0f).putFloat(0.5f)), 0f)
        assertThrows(IllegalStateException::class.java) { read(99, buffer()) }
    }
}
