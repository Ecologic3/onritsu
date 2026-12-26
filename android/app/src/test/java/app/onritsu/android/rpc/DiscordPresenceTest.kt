package app.onritsu.android.rpc

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DiscordPresenceTest {
    private val wish = DiscordPresence.Wish("Song", "Artist", null, null, 200_000L, 0L, 1f)

    @Test
    fun theOwnPictureStandsInForAMissingCover() {
        fun image(wish: DiscordPresence.Wish) =
            DiscordPresence.buildActivity(wish).getJSONObject("assets").getString("large_image")
        assertEquals(DiscordPresence.FALLBACK_ART, image(wish))
        assertEquals("https://covers.example.com/a.jpg", image(wish.copy(coverUrl = "https://covers.example.com/a.jpg")))
    }

    @Test
    fun theThirdLineIsTheAlbumOrMissing() {
        fun line(album: String?) =
            DiscordPresence.buildActivity(wish.copy(album = album)).getJSONObject("assets").optString("large_text")
        assertEquals("Album", line("Album"))
        assertEquals("", line(null))
        assertEquals("", line(" "))
    }
}
