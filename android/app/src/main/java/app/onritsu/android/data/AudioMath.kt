package app.onritsu.android.data

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.round

object AudioMath {
    const val TARGET_LUFS = -14.0
    const val MAX_TRUE_PEAK_DB = -1.0
    const val MAX_BOOST_DB = 10.0

    fun computeEvenVolumeGainDb(integratedLufs: Double, truePeakDb: Double): Double {
        val rawGain = TARGET_LUFS - integratedLufs
        val peakCap = MAX_TRUE_PEAK_DB - truePeakDb
        val clamped = min(min(rawGain, peakCap), MAX_BOOST_DB)
        return round(clamped * 100.0) / 100.0
    }

    /**
     * Splits an EBU R128 gain adjustment into:
     * - [volumeScale] in (0f..1f] for cuts (gainDb < 0)
     * - [boostMillibels] >= 0 for Android LoudnessEnhancer when boosting (gainDb > 0)
     */
    fun splitGainForAndroid(gainDb: Double?): Pair<Float, Int> {
        if (gainDb == null || !gainDb.isFinite()) return 1f to 0
        return if (gainDb < 0.0) {
            val scale = 10.0.pow(gainDb / 20.0).toFloat().coerceIn(0.05f, 1.0f)
            scale to 0
        } else {
            val mb = (gainDb.coerceAtMost(MAX_BOOST_DB) * 100.0).toInt()
            1f to mb
        }
    }

    /** Snaps playback speed to 0.05 increments with sticky 1.0x detent (parity with Web). */
    fun snapSpeed(raw: Float): Float {
        var snapped = round(raw * 20f) / 20f
        if (abs(snapped - 1.0f) < 0.04f) snapped = 1.0f
        return snapped.coerceIn(0.5f, 2.0f)
    }
}
