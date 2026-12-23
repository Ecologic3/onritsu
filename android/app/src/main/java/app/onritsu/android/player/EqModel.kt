package app.onritsu.android.player

import app.onritsu.android.data.AudioMath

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
    /** Puts saved levels on the bands this device has. Missing levels stay flat. */
    fun withLevels(bands: List<EqBandInfo>, levelsMb: List<Int>): List<EqBandInfo> =
        bands.map { band ->
            band.copy(levelMb = (levelsMb.getOrNull(band.index) ?: 0).coerceIn(band.minMb, band.maxMb))
        }

    fun withLevel(bands: List<EqBandInfo>, index: Int, levelMb: Int): List<EqBandInfo> =
        bands.map { band ->
            if (band.index == index) band.copy(levelMb = levelMb.coerceIn(band.minMb, band.maxMb)) else band
        }

    fun preset(bands: List<EqBandInfo>, name: String): List<EqBandInfo> {
        val curveDb = when (name) {
            "Bass Boost" -> listOf(5.0, 3.0, 0.0, 0.5, 1.0)
            "Vocal" -> listOf(-2.0, 1.0, 3.5, 2.0, -1.0)
            "Treble" -> listOf(-1.0, 0.0, 1.0, 3.5, 4.5)
            "Acoustic" -> listOf(2.0, 1.0, 1.5, 2.5, 1.5)
            else -> listOf(0.0)
        }
        return bands.mapIndexed { i, band ->
            val point = if (bands.size <= 1) 0 else (i * (curveDb.size - 1)) / (bands.size - 1)
            band.copy(levelMb = (curveDb[point] * 100.0).toInt().coerceIn(band.minMb, band.maxMb))
        }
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
