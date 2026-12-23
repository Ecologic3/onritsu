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

    @Test
    fun theImageAssetStandsInForAMissingCover() {
        val wish = DiscordPresence.Wish(1L, "Song", "Artist", null, null, 200_000L, 0L, 1f)
        fun image(wish: DiscordPresence.Wish) =
            DiscordPresence.buildActivity(wish).getJSONObject("assets").getString("large_image")
        assertEquals("music", image(wish))
        assertEquals("https://covers.example.com/a.jpg", image(wish.copy(coverUrl = "https://covers.example.com/a.jpg")))
    }
}
