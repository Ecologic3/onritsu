package app.onritsu.android.player

import app.onritsu.android.data.AudioMath
import kotlin.math.ln
import kotlin.math.roundToInt

data class EqBandInfo(
    val index: Int,
    val centerFreqHz: Int,
    val levelMb: Int,
    val minMb: Int,
    val maxMb: Int,
)

/** What to send to the platform for one track: volume for cuts, enhancer gain for boosts. */
data class OutputGain(val volume: Float, val boostMb: Int)

object EqModel {
    val PRESETS = listOf("Flat", "Bass Boost", "Vocal", "Treble", "Acoustic")

    /** Name of the preset [bands] are set to, or null when they were moved by hand. */
    fun presetOf(bands: List<EqBandInfo>): String? =
        PRESETS.firstOrNull { name -> preset(bands, name).map { it.levelMb } == bands.map { it.levelMb } }

    /** Puts saved levels on the bands this device has. Missing levels stay flat. */
    fun withLevels(bands: List<EqBandInfo>, levelsMb: List<Int>): List<EqBandInfo> =
        bands.map { band ->
            band.copy(levelMb = (levelsMb.getOrNull(band.index) ?: 0).coerceIn(band.minMb, band.maxMb))
        }

    fun withLevel(bands: List<EqBandInfo>, index: Int, levelMb: Int): List<EqBandInfo> =
        bands.map { band ->
            if (band.index == index) band.copy(levelMb = levelMb.coerceIn(band.minMb, band.maxMb)) else band
        }

    /** The ten bands of the web app, which the presets are made for. */
    private val CURVE_HZ = listOf(32, 64, 125, 250, 500, 1_000, 2_000, 4_000, 8_000, 16_000)

    /** Sets every band to the preset's level at its frequency, whichever bands the phone has. */
    fun preset(bands: List<EqBandInfo>, name: String): List<EqBandInfo> {
        val curveDb = when (name) {
            "Bass Boost" -> listOf(5.0, 4.5, 3.0, 1.5, 0.0, 0.0, 0.0, 0.5, 1.0, 1.0)
            "Vocal" -> listOf(-2.0, -1.0, 0.0, 2.0, 3.5, 4.0, 3.0, 1.0, -1.0, -2.0)
            "Treble" -> listOf(-1.0, -1.0, 0.0, 0.0, 0.5, 1.5, 3.0, 4.0, 4.5, 4.0)
            "Acoustic" -> listOf(2.0, 1.5, 1.0, 0.5, 1.5, 1.5, 2.0, 2.5, 2.0, 1.0)
            else -> List(CURVE_HZ.size) { 0.0 }
        }
        return bands.map { band ->
            band.copy(levelMb = (levelAt(band.centerFreqHz, curveDb) * 100.0).roundToInt().coerceIn(band.minMb, band.maxMb))
        }
    }

    private fun levelAt(hz: Int, curveDb: List<Double>): Double {
        val above = CURVE_HZ.indexOfFirst { it >= hz }
        if (above == 0) return curveDb.first()
        if (above < 0) return curveDb.last()
        val low = CURVE_HZ[above - 1].toDouble()
        val share = ln(hz / low) / ln(CURVE_HZ[above] / low)
        return curveDb[above - 1] + share * (curveDb[above] - curveDb[above - 1])
    }

    /**
     * Splits an Even Volume gain into a cut and a boost. The gain already leaves the track's true
     * peak below full scale, so the highest raised EQ band is taken off a boost: both together
     * would clip.
     */
    fun outputGain(gainDb: Double?, eqEnabled: Boolean, bands: List<EqBandInfo>): OutputGain {
        if (gainDb == null || !gainDb.isFinite()) return OutputGain(1f, 0)
        val (volume, boostMb) = AudioMath.splitGainForAndroid(gainDb)
        val eqPeakMb = if (eqEnabled) bands.maxOfOrNull { it.levelMb }?.coerceAtLeast(0) ?: 0 else 0
        return OutputGain(volume, (boostMb - eqPeakMb).coerceAtLeast(0))
    }
}
