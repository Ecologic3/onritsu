package app.onritsu.android.player

import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import app.onritsu.android.data.AudioMath

data class EqBandInfo(
    val index: Int,
    val centerFreqHz: Int,
    val levelMb: Int,
    val minMb: Int,
    val maxMb: Int,
)

class AudioEffectsManager {
    private var sessionId: Int = 0
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var equalizer: Equalizer? = null

    fun attach(audioSessionId: Int, eqEnabled: Boolean, savedLevelsMb: List<Int>): List<EqBandInfo> {
        if (audioSessionId == 0) return emptyList()
        if (audioSessionId == sessionId && equalizer != null) {
            return currentBands()
        }
        release()
        sessionId = audioSessionId

        runCatching {
            loudnessEnhancer = LoudnessEnhancer(audioSessionId).apply { enabled = false }
        }
        runCatching {
            val eq = Equalizer(0, audioSessionId)
            val bands = eq.numberOfBands.toInt()
            val range = eq.bandLevelRange
            for (i in 0 until bands) {
                val lvl = savedLevelsMb.getOrNull(i)
                    ?.coerceIn(range[0].toInt(), range[1].toInt())
                    ?: 0
                eq.setBandLevel(i.toShort(), lvl.toShort())
            }
            eq.enabled = eqEnabled
            equalizer = eq
        }
        return currentBands()
    }

    /**
     * Applies EBU R128 loudness gain: returns volume multiplier in (0..1] for ExoPlayer,
     * and drives [LoudnessEnhancer] for headroom-safe positive boosts.
     */
    fun applyEvenVolume(enabled: Boolean, gainDb: Double?): Float {
        if (!enabled || gainDb == null) {
            runCatching {
                loudnessEnhancer?.setTargetGain(0)
                loudnessEnhancer?.enabled = false
            }
            return 1.0f
        }
        val (scale, boostMb) = AudioMath.splitGainForAndroid(gainDb)
        runCatching {
            loudnessEnhancer?.setTargetGain(boostMb)
            loudnessEnhancer?.enabled = boostMb > 0
        }
        return scale
    }

    fun setEqEnabled(enabled: Boolean) {
        runCatching { equalizer?.enabled = enabled }
    }

    fun setBandLevel(bandIndex: Int, levelMb: Int): List<EqBandInfo> {
        runCatching {
            val eq = equalizer ?: return currentBands()
            val range = eq.bandLevelRange
            val clamped = levelMb.coerceIn(range[0].toInt(), range[1].toInt())
            eq.setBandLevel(bandIndex.toShort(), clamped.toShort())
        }
        return currentBands()
    }

    fun applyPreset(name: String): List<EqBandInfo> {
        val eq = equalizer ?: return emptyList()
        val bands = eq.numberOfBands.toInt()
        val range = eq.bandLevelRange
        val minMb = range[0].toInt()
        val maxMb = range[1].toInt()

        val curveDb = when (name) {
            "Bass Boost" -> listOf(5.0, 3.0, 0.0, 0.5, 1.0)
            "Vocal" -> listOf(-2.0, 1.0, 3.5, 2.0, -1.0)
            "Treble" -> listOf(-1.0, 0.0, 1.0, 3.5, 4.5)
            "Acoustic" -> listOf(2.0, 1.0, 1.5, 2.5, 1.5)
            else -> List(bands) { 0.0 }
        }
        for (i in 0 until bands) {
            val mappedIdx = if (bands <= 1) 0 else (i * (curveDb.size - 1)) / (bands - 1)
            val mb = (curveDb[mappedIdx] * 100.0).toInt().coerceIn(minMb, maxMb)
            runCatching { eq.setBandLevel(i.toShort(), mb.toShort()) }
        }
        setEqEnabled(name != "Flat")
        return currentBands()
    }

    fun currentBands(): List<EqBandInfo> {
        val eq = equalizer ?: return emptyList()
        return runCatching {
            val range = eq.bandLevelRange
            val count = eq.numberOfBands.toInt()
            (0 until count).map { i ->
                EqBandInfo(
                    index = i,
                    centerFreqHz = eq.getCenterFreq(i.toShort()) / 1000,
                    levelMb = eq.getBandLevel(i.toShort()).toInt(),
                    minMb = range[0].toInt(),
                    maxMb = range[1].toInt(),
                )
            }
        }.getOrDefault(emptyList())
    }

    fun release() {
        runCatching { loudnessEnhancer?.release() }
        runCatching { equalizer?.release() }
        loudnessEnhancer = null
        equalizer = null
        sessionId = 0
    }
}
