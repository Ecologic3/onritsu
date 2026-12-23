package app.onritsu.android.rpc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DiscordPresenceTest {
    @Test
    fun theUsersApplicationWinsOverTheBuiltInOne() {
        assertEquals(42L, DiscordPresence.resolveAppId(" 42 ", "7"))
        assertEquals(7L, DiscordPresence.resolveAppId("", "7"))
        assertNull(DiscordPresence.resolveAppId("", ""))
        assertNull(DiscordPresence.resolveAppId("not a number", "7"))
    }
}
