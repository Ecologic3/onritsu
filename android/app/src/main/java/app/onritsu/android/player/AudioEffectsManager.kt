package app.onritsu.android.player

import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer

/**
 * Drives the platform equalizer and loudness enhancer. The band levels live here, not in the
 * effect, so they survive a service restart and devices without an equalizer. During a crossfade
 * two players run, each with effects of its own.
 */
class AudioEffectsManager(private var savedLevelsMb: List<Int>, private var eqEnabled: Boolean) {
    private class Effects(val enhancer: LoudnessEnhancer?, val equalizer: Equalizer?)

    private val sessions = HashMap<Int, Effects>()

    /** Whether this device has an equalizer, or null while no player was attached yet. */
    var isAvailable: Boolean? = null
        private set

    /** Empty until the device's equalizer was seen once. */
    var bands: List<EqBandInfo> = emptyList()
        private set

    fun attach(audioSessionId: Int) {
        if (audioSessionId == 0 || audioSessionId in sessions) return
        val equalizer = runCatching { Equalizer(0, audioSessionId) }.getOrNull()
        val enhancer = runCatching { LoudnessEnhancer(audioSessionId).apply { enabled = false } }.getOrNull()
        sessions[audioSessionId] = Effects(enhancer, equalizer)
        runCatching { equalizer?.let { bands = EqModel.withLevels(readBands(it), savedLevelsMb) } }
        isAvailable = equalizer != null && bands.isNotEmpty()
        pushBands()
        setEqEnabled(eqEnabled)
    }

    /** Applies the Even Volume gain in dB, or none for null, and returns the player volume. */
    fun applyGain(audioSessionId: Int, gainDb: Double?): Float {
        val effects = sessions[audioSessionId]
        val gain = EqModel.outputGain(gainDb, eqEnabled && effects?.equalizer != null, bands)
        runCatching {
            effects?.enhancer?.setTargetGain(gain.boostMb)
            effects?.enhancer?.enabled = gain.boostMb > 0
        }
        return gain.volume
    }

    fun setEqEnabled(enabled: Boolean) {
        eqEnabled = enabled
        equalizers().forEach { runCatching { it.enabled = enabled } }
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
        for (eq in equalizers()) for (band in bands) {
            runCatching { eq.setBandLevel(band.index.toShort(), band.levelMb.toShort()) }
        }
    }

    private fun equalizers() = sessions.values.mapNotNull { it.equalizer }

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
        for (effects in sessions.values) {
            runCatching { effects.enhancer?.release() }
            runCatching { effects.equalizer?.release() }
        }
        sessions.clear()
    }
}
