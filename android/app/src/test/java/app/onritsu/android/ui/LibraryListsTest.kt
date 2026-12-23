package app.onritsu.android.ui

import app.onritsu.android.data.api.SyncedLineDto
import app.onritsu.android.data.db.TrackEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class LibraryListsTest {
    private fun track(id: String, title: String = id, artist: String = "Artist", album: String? = null, relPath: String = "$id.flac") =
        TrackEntity(
            id = id,
            source = "local",
            relPath = relPath,
            format = "flac",
            durationMs = 1_000L,
            title = title,
            artist = artist,
            album = album,
        )

    @Test
    fun searchMatchesTitleArtistAndAlbum() {
        val tracks = listOf(track("1", title = "Usseewa"), track("2", artist = "ADO"), track("3", album = "Adore"), track("4"))
        assertEquals(listOf("2", "3"), filterTracks(tracks, " ado ").map { it.id })
        assertSame(tracks, filterTracks(tracks, "  "))
    }

    @Test
    fun groupsArtistsIgnoringCaseInTheOrder() {
        val groups = groupArtists(listOf(track("1", artist = "ado"), track("2", artist = "Zutomayo"), track("3", artist = "Aimer"), track("4", artist = "ado")))
        assertEquals(listOf("ado", "Aimer", "Zutomayo"), groups.map { it.name })
        assertEquals(2, groups.first().tracks.size)
    }

    @Test
    fun listsOnlyTheOpenFolder() {
        val tracks = listOf(
            track("1", relPath = "Music/a.flac"),
            track("2", relPath = "/Music/FLAC/b.flac"),
            track("3", relPath = "Music\\FLAC\\deep\\c.flac"),
            track("4", relPath = "Musical/d.flac"),
        )
        val root = listFolder(tracks, "")
        assertEquals(listOf(FolderEntry("Music", 3), FolderEntry("Musical", 1)), root.folders)
        val music = listFolder(tracks, "Music")
        assertEquals(listOf(FolderEntry("FLAC", 2)), music.folders)
        assertEquals(listOf("1"), music.tracks.map { it.id })
    }

    @Test
    fun queueKeysStayUniqueForRepeatedTracks() {
        assertEquals(listOf("a#1", "b#1", "a#2"), occurrenceKeys(listOf("a", "b", "a")))
    }

    @Test
    fun movesItemsWithinBounds() {
        assertEquals(listOf("b", "a", "c"), listOf("a", "b", "c").withMoved(1, 0))
        assertEquals(listOf("a", "c", "b"), listOf("a", "b", "c").withMoved(1, 2))
        assertEquals(listOf("a", "b"), listOf("a", "b").withMoved(1, 2))
    }

    @Test
    fun findsTheLyricLineBeingSung() {
        val lines = listOf(SyncedLineDto(1.0, "one"), SyncedLineDto(5.0, "two"))
        assertEquals(-1, activeLyricIndex(lines, 0L))
        assertEquals(0, activeLyricIndex(lines, 1_000L))
        assertEquals(1, activeLyricIndex(lines, 4_900L))
        assertEquals(-1, activeLyricIndex(emptyList(), 4_900L))
    }

    @Test
    fun seekTargetStaysInsideTheTrack() {
        assertEquals(30_000L, seekTarget(50f, 100, 60_000L))
        assertEquals(0L, seekTarget(-20f, 100, 60_000L))
        assertEquals(60_000L, seekTarget(500f, 100, 60_000L))
        assertEquals(0L, seekTarget(50f, 0, 60_000L))
        assertEquals(0f, playedFraction(1_000L, 0L), 0f)
        assertEquals(1f, playedFraction(9_000L, 5_000L), 0f)
    }
}
