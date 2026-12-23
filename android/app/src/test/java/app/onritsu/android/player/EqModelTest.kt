package app.onritsu.android.player

import org.junit.Assert.assertEquals
import org.junit.Test

class EqModelTest {
    private val flat = (0 until 5).map { EqBandInfo(it, 60 shl it, 0, -1_500, 1_500) }

    @Test
    fun savedLevelsAreFittedToTheDevice() {
        val bands = EqModel.withLevels(flat, listOf(300, -9_000, 9_000))
        assertEquals(listOf(300, -1_500, 1_500, 0, 0), bands.map { it.levelMb })
    }

    @Test
    fun aRaisedBandIsTakenOffTheBoost() {
        val raised = EqModel.withLevel(flat, 0, 200)
        assertEquals(OutputGain(1f, 300), EqModel.outputGain(3.0, eqEnabled = false, bands = raised))
        assertEquals(OutputGain(1f, 100), EqModel.outputGain(3.0, eqEnabled = true, bands = raised))
        assertEquals(OutputGain(1f, 0), EqModel.outputGain(1.0, eqEnabled = true, bands = raised))
    }

    @Test
    fun aLoweredEqualizerDoesNotAddBoost() {
        val lowered = flat.map { it.copy(levelMb = -600) }
        assertEquals(OutputGain(1f, 300), EqModel.outputGain(3.0, eqEnabled = true, bands = lowered))
    }

    @Test
    fun cutsUseTheVolumeAndUnknownGainDoesNothing() {
        val cut = EqModel.outputGain(-6.0, eqEnabled = true, bands = flat)
        assertEquals(0.501f, cut.volume, 0.001f)
        assertEquals(0, cut.boostMb)
        assertEquals(OutputGain(1f, 0), EqModel.outputGain(null, eqEnabled = true, bands = flat))
    }
}
