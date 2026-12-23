package app.onritsu.android.ui

import app.onritsu.android.data.AlbumKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NavStateTest {
    private fun NavState.backPresses(): List<NavState> = generateSequence(back()) { it.back() }.toList()

    @Test
    fun backGoesFromArtistToListToHomeToExit() {
        val open = NavState(tab = MainTab.LIBRARY).browse(BrowseMode.ARTISTS).copy(artist = "Ado")
        val steps = open.backPresses()
        assertEquals(2, steps.size)
        assertEquals(MainTab.LIBRARY, steps[0].tab)
        assertEquals(BrowseMode.ARTISTS, steps[0].browseMode)
        assertNull(steps[0].artist)
        assertEquals(MainTab.HOME, steps[1].tab)
    }

    @Test
    fun backGoesFromAlbumToList() {
        val open = NavState(tab = MainTab.LIBRARY, browseMode = BrowseMode.ALBUMS, album = AlbumKey("Zanmu", "Ado", false))
        assertEquals(open.copy(album = null), open.back())
    }

    @Test
    fun backClimbsFoldersOneLevelAtATime() {
        val open = NavState(tab = MainTab.LIBRARY, browseMode = BrowseMode.FOLDERS).openFolder("Music").openFolder("FLAC")
        assertEquals("Music/FLAC", open.folderPath)
        assertEquals(listOf("Music", "", ""), open.backPresses().map { it.folderPath })
        assertEquals(MainTab.HOME, open.backPresses().last().tab)
    }

    @Test
    fun backClosesPlaylistBeforeLeavingTheTab() {
        val custom = NavState(tab = MainTab.PLAYLISTS, playlistId = "p1")
        val smart = NavState(tab = MainTab.PLAYLISTS, smartPlaylist = SmartPlaylist.FAVORITES)
        assertEquals(NavState(tab = MainTab.PLAYLISTS), custom.back())
        assertEquals(NavState(tab = MainTab.PLAYLISTS), smart.back())
    }

    @Test
    fun backClosesPlayerThenImportThenTab() {
        val open = NavState(tab = MainTab.SETTINGS, showImport = true, showNowPlaying = true)
        val steps = open.backPresses()
        assertEquals(listOf(false, false, false), steps.map { it.showNowPlaying })
        assertEquals(listOf(true, false, false), steps.map { it.showImport })
        assertEquals(listOf(MainTab.SETTINGS, MainTab.SETTINGS, MainTab.HOME), steps.map { it.tab })
    }

    @Test
    fun backLeavesTheAppFromHomeEvenWithAnArtistOpenInLibrary() {
        assertNull(NavState().back())
        assertNull(NavState(tab = MainTab.HOME, browseMode = BrowseMode.ARTISTS, artist = "Ado").back())
    }

    @Test
    fun switchingTabsKeepsDetailsAndTappingTheOpenTabClosesThem() {
        val open = NavState(tab = MainTab.LIBRARY, browseMode = BrowseMode.ARTISTS, artist = "Ado")
        assertEquals("Ado", open.selectTab(MainTab.STATS).selectTab(MainTab.LIBRARY).artist)
        assertNull(open.selectTab(MainTab.LIBRARY).artist)
    }

    @Test
    fun survivesSavingAndRestoring() {
        val full = NavState(
            tab = MainTab.LIBRARY,
            browseMode = BrowseMode.ALBUMS,
            artist = "Ado",
            album = AlbumKey("Singles", "Ado", true),
            folderPath = "Music/FLAC",
            smartPlaylist = SmartPlaylist.NEVER_PLAYED,
            playlistId = "remote_pl_1",
            showImport = true,
            showNowPlaying = true,
        )
        assertEquals(full, NavState.fromSaved(full.toSaved()))
        assertEquals(NavState(), NavState.fromSaved(NavState().toSaved()))
        assertEquals(NavState(), NavState.fromSaved(listOf("REMOVED_TAB", "REMOVED_MODE")))
    }

    @Test
    fun everyLibraryPageHasItsOwnKey() {
        val base = NavState(tab = MainTab.LIBRARY)
        val keys = listOf(
            base,
            base.browse(BrowseMode.OFFLINE),
            base.browse(BrowseMode.ARTISTS),
            base.browse(BrowseMode.ARTISTS).copy(artist = "artists"),
            base.browse(BrowseMode.ALBUMS),
            base.browse(BrowseMode.ALBUMS).copy(album = AlbumKey("Singles", "Ado", true)),
            base.browse(BrowseMode.ALBUMS).copy(album = AlbumKey("Singles", "Ado", false)),
            base.browse(BrowseMode.FOLDERS),
            base.browse(BrowseMode.FOLDERS).openFolder("Music"),
        ).map { it.libraryPageKey }
        assertEquals(keys.size, keys.toSet().size)
    }
}
