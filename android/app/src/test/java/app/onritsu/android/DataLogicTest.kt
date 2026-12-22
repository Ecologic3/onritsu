package app.onritsu.android

import app.onritsu.android.data.AudioMath
import app.onritsu.android.data.LrcParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DataLogicTest {
    @Test
    fun parsesSyncedLrcTimestampsMatchingServer() {
        val raw = "[ar:Ado]\n[00:12.50]First line\n[01:05.00][01:10.25]Chorus\n"
        val lines = LrcParser.parse(raw)
        assertEquals(3, lines.size)
        assertEquals(12.5, lines[0].t, 1e-4)
        assertEquals("First line", lines[0].text)
        assertEquals(65.0, lines[1].t, 1e-4)
        assertEquals("Chorus", lines[2].text)
    }

    @Test
    fun computesEvenVolumeGainAndAndroidSplit() {
        assertEquals(-6.0, AudioMath.computeEvenVolumeGainDb(-8.0, -0.5), 1e-4)
        assertEquals(2.0, AudioMath.computeEvenVolumeGainDb(-20.0, -3.0), 1e-4)
        assertEquals(10.0, AudioMath.computeEvenVolumeGainDb(-35.0, -20.0), 1e-4)

        val (cutScale, cutBoost) = AudioMath.splitGainForAndroid(-6.0)
        assertTrue(cutScale in 0.49f..0.51f)
        assertEquals(0, cutBoost)

        val (boostScale, boostMb) = AudioMath.splitGainForAndroid(4.5)
        assertEquals(1.0f, boostScale, 1e-4f)
        assertEquals(450, boostMb)
    }

    @Test
    fun snapsPlaybackSpeedWithSticky1x() {
        assertEquals(1.0f, AudioMath.snapSpeed(0.98f), 1e-4f)
        assertEquals(1.0f, AudioMath.snapSpeed(1.02f), 1e-4f)
        assertEquals(1.25f, AudioMath.snapSpeed(1.24f), 1e-4f)
        assertEquals(0.5f, AudioMath.snapSpeed(0.2f), 1e-4f)
        assertEquals(2.0f, AudioMath.snapSpeed(3.0f), 1e-4f)
    }
}
