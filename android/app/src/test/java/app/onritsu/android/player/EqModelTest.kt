package app.onritsu.android.player

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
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

    /** The numbers are the presets of the web app. */
    @Test
    fun presetsFollowTheCurveOfTheWebAppAtTheBandsOfThePhone() {
        fun levels(name: String, vararg hz: Int) =
            EqModel.preset(hz.mapIndexed { i, it -> EqBandInfo(i, it, 0, -1_500, 1_500) }, name).map { it.levelMb }
        val web = intArrayOf(32, 64, 125, 250, 500, 1_000, 2_000, 4_000, 8_000, 16_000)
        assertEquals(listOf(500, 450, 300, 150, 0, 0, 0, 50, 100, 100), levels("Bass Boost", *web))
        assertEquals(listOf(-200, -100, 0, 200, 350, 400, 300, 100, -100, -200), levels("Vocal", *web))
        assertEquals(listOf(-100, -100, 0, 0, 50, 150, 300, 400, 450, 400), levels("Treble", *web))
        assertEquals(listOf(200, 150, 100, 50, 150, 150, 200, 250, 200, 100), levels("Acoustic", *web))
        assertEquals(listOf(455, 168, 0, 42, 100), levels("Bass Boost", 60, 230, 910, 3_600, 14_000))
        assertEquals(listOf(500, 100), levels("Bass Boost", 20, 20_000))
    }

    @Test
    fun aPresetIsRecognizedUntilABandMoves() {
        for (name in EqModel.PRESETS) assertEquals(name, EqModel.presetOf(EqModel.preset(flat, name)))
        assertEquals("Flat", EqModel.presetOf(flat))
        assertNull(EqModel.presetOf(EqModel.withLevel(flat, 2, 150)))
    }
}
