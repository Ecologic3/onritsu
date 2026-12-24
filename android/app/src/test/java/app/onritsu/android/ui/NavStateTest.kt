package app.onritsu.android.ui

import app.onritsu.android.data.AlbumKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NavStateTest {
    private val artist = Page.Artist("Ado")
    private fun open(vararg pages: Page) = pages.fold(NavState()) { nav, page -> nav.open(page) }
    private fun NavState.backPages(): List<Page> = generateSequence(back()) { it.back() }.map { it.page }.toList()

    @Test
    fun startsWithAllSongsAndLeavesFromThere() {
        assertEquals(Page.Fixed.ALL, NavState().page)
        assertNull(NavState().back())
    }

    @Test
    fun backGoesThroughTheOpenedPages() {
        val nav = open(Page.Fixed.ARTISTS, artist, Page.Fixed.SETTINGS)
        assertEquals(listOf(artist, Page.Fixed.ARTISTS, Page.Fixed.ALL), nav.backPages())
    }

    @Test
    fun backClosesNowPlayingFirst() {
        val nav = open(artist).copy(showNowPlaying = true)
        assertEquals(nav.copy(showNowPlaying = false), nav.back())
    }

    @Test
    fun aFilterIsThereAgainAfterBackAndGoneOnANewVisit() {
        val filtered = open(Page.Fixed.ARTISTS).filter("ado", open = true)
        val back = filtered.open(artist).back()!!
        assertEquals(filtered.entry, back.entry)
        assertEquals("", filtered.open(artist).open(Page.Fixed.ARTISTS).entry.filter)
    }

    @Test
    fun aPageIsOnlyOpenOnce() {
        val nav = open(Page.Fixed.ARTISTS, artist, Page.Fixed.ARTISTS)
        assertEquals(listOf(artist, Page.Fixed.ALL), nav.backPages())
        assertEquals(listOf(Page.Fixed.ALL), open(artist, Page.Fixed.ALL).entries.map { it.page })
        assertEquals(3, open(Page.Fixed.QUEUE, artist).entries.map { it.id }.toSet().size)
    }

    @Test
    fun openingTheOpenPageStartsItAnew() {
        val nav = open(artist).filter("x").copy(showNowPlaying = true)
        val again = nav.open(artist)
        assertEquals(artist, again.page)
        assertFalse(again.showNowPlaying)
        assertEquals("", again.entry.filter)
        assertTrue(again.entry.id != nav.entry.id)
        assertEquals(listOf(Page.Fixed.ALL), again.backPages())
        assertEquals(1, NavState().open(Page.Fixed.ALL).entries.size)
    }

    @Test
    fun aDeletedPlaylistLeavesNoPageBehind() {
        val playlist = Page.Playlist("p1")
        val nav = open(Page.Fixed.STATS, playlist).close(playlist)
        assertEquals(Page.Fixed.STATS, nav.page)
        assertEquals(NavState(), NavState().close(Page.Fixed.ALL))
    }

    @Test
    fun survivesSavingAndRestoring() {
        val full = open(
            Page.Fixed.LIBRARIES,
            Page.Playlist("remote_pl_1"),
            artist,
            Page.Album(AlbumKey("Singles", "Ado", true)),
            Page.Folder("Music").child("FLAC"),
        ).filter("a \"b\"", open = true).copy(showNowPlaying = true)
        assertEquals(full, NavState.fromSaved(full.toSaved()))
        assertEquals(NavState(), NavState.fromSaved(NavState().toSaved()))
        assertEquals(NavState(), NavState.fromSaved("REMOVED"))
    }

    @Test
    fun everyPageHasItsOwnKeyAndARowInTheMenu() {
        val details = listOf(
            Page.Playlist("all"),
            Page.Artist("artists"),
            Page.Album(AlbumKey("Singles", "Ado", true)),
            Page.Album(AlbumKey("Singles", "Ado", false)),
            Page.Folder("Music"),
        )
        val keys = (Page.Fixed.entries + details).map { it.key }
        assertEquals(keys.size, keys.toSet().size)
        assertEquals("artists", artist.menuKey)
        assertEquals("settings", Page.Fixed.STATUS.menuKey)
        assertTrue(Page.Fixed.STATUS.isDetail && artist.isDetail)
        assertFalse(Page.Fixed.ARTISTS.isDetail || Page.Playlist("p1").isDetail)
        assertEquals("Music/FLAC", Page.Folder("Music").child("FLAC").path)
    }
}
