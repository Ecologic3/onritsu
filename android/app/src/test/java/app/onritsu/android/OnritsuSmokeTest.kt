package app.onritsu.android

import org.junit.Assert.assertEquals
import org.junit.Test

class OnritsuSmokeTest {
    @Test
    fun versionAndMathSanity() {
        assertEquals("0.1.0", BuildConfig.VERSION_NAME)
    }
}
