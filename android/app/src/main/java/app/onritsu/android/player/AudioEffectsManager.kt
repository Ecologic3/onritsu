package app.onritsu.android.player

import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer

/**
 * Drives the platform equalizer and loudness enhancer. The band levels live here, not in the
 * effect, so they survive a service restart and devices without an equalizer.
 */
class AudioEffectsManager(private var savedLevelsMb: List<Int>, private var eqEnabled: Boolean) {
    private var sessionId: Int = 0
    private var loudnessEnhancer: LoudnessEnhancer? = null
    private var equalizer: Equalizer? = null

    /** Whether this device has an equalizer, or null while no player was attached yet. */
    var isAvailable: Boolean? = null
        private set

    /** Empty until the device's equalizer was seen once. */
    var bands: List<EqBandInfo> = emptyList()
        private set

    fun attach(audioSessionId: Int) {
        if (audioSessionId == 0 || audioSessionId == sessionId) return
        release()
        sessionId = audioSessionId

        runCatching {
            loudnessEnhancer = LoudnessEnhancer(audioSessionId).apply { enabled = false }
        }
        runCatching {
            val eq = Equalizer(0, audioSessionId)
            equalizer = eq
            bands = EqModel.withLevels(readBands(eq), savedLevelsMb)
        }
        isAvailable = equalizer != null && bands.isNotEmpty()
        pushBands()
        setEqEnabled(eqEnabled)
    }

    /** Applies the Even Volume gain in dB, or none for null, and returns the player volume. */
    fun applyGain(gainDb: Double?): Float {
        val gain = EqModel.outputGain(gainDb, eqEnabled && equalizer != null, bands)
        runCatching {
            loudnessEnhancer?.setTargetGain(gain.boostMb)
            loudnessEnhancer?.enabled = gain.boostMb > 0
        }
        return gain.volume
    }

    fun setEqEnabled(enabled: Boolean) {
        eqEnabled = enabled
        runCatching { equalizer?.enabled = enabled }
    }

    fun setBandLevel(index: Int, levelMb: Int) = updateBands(EqModel.withLevel(bands, index, levelMb))

    fun applyPreset(name: String) = updateBands(EqModel.preset(bands, name))

    /** Takes over levels that were saved for this or another device. */
    fun restoreLevels(levelsMb: List<Int>) {
        savedLevelsMb = levelsMb
        bands = EqModel.withLevels(bands, levelsMb)
        pushBands()
    }

    private fun updateBands(next: List<EqBandInfo>) {
        if (next.isEmpty()) return
        bands = next
        savedLevelsMb = next.map { it.levelMb }
        pushBands()
    }

    private fun pushBands() {
        val eq = equalizer ?: return
        bands.forEach { band ->
            runCatching { eq.setBandLevel(band.index.toShort(), band.levelMb.toShort()) }
        }
    }

    private fun readBands(eq: Equalizer): List<EqBandInfo> {
        val range = eq.bandLevelRange
        return (0 until eq.numberOfBands.toInt()).map { i ->
            EqBandInfo(
                index = i,
                centerFreqHz = eq.getCenterFreq(i.toShort()) / 1000,
                levelMb = 0,
                minMb = range[0].toInt(),
                maxMb = range[1].toInt(),
            )
        }
    }

    fun release() {
        runCatching { loudnessEnhancer?.release() }
        runCatching { equalizer?.release() }
        loudnessEnhancer = null
        equalizer = null
        sessionId = 0
    }
}
