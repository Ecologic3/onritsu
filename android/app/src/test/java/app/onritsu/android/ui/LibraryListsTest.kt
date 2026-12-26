package app.onritsu.android.ui

import android.app.Application
import app.onritsu.android.data.StatsLayout
import app.onritsu.android.data.TrackGrouping
import app.onritsu.android.data.api.SyncedLineDto
import app.onritsu.android.data.db.TrackEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDate

/** Sorting needs the collator of Android. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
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

    private fun List<TrackEntity>.shown(filter: String = "", sort: SortOrder = SortOrder.DEFAULT) =
        shownSongs(this, filter, sort).items.map { it.track.id }

    @Test
    fun everyWordOfTheFilterHasToMatchTitleArtistOrAlbum() {
        val tracks = listOf(track("1", title = "Usseewa"), track("2", artist = "ADO"), track("3", album = "Adore"), track("4"))
        assertEquals(listOf("2", "3"), tracks.shown(" ado "))
        assertEquals(listOf("1", "2", "3", "4"), tracks.shown("  "))
        val dvorak = listOf(track("1", title = "Largo", artist = "Antonín Dvořák"), track("2", title = "Largo", artist = "Händel"))
        assertEquals(listOf("1"), dvorak.shown("dvorak LARGO"))
        assertEquals(listOf("2"), dvorak.shown("Händel"))
        assertEquals(emptyList<String>(), dvorak.shown("dvorak handel"))
    }

    @Test
    fun aFilteredListRemembersThePlaceInTheWholeOne() {
        val items = shownSongs(listOf(track("a"), track("b"), track("a")), "", SortOrder.TITLE).items
        assertEquals(listOf("a#1" to 0, "a#2" to 2, "b#1" to 1), items.map { it.key to it.index })
    }

    @Test
    fun sortsByLocaleAndKeepsTheOrderOfEqualSongs() {
        val tracks = listOf(track("1", title = "zebra"), track("2", title = "Část 10"), track("3", title = "část 2"), track("4", title = "Zebra"))
        assertEquals(listOf("3", "2", "1", "4"), tracks.shown(sort = SortOrder.TITLE))
        val timed = listOf(track("1").copy(durationMs = 3L, createdAt = 5L), track("2").copy(durationMs = 1L, createdAt = 9L))
        assertEquals(listOf("2", "1"), timed.shown(sort = SortOrder.LENGTH))
        assertEquals(listOf("2", "1"), timed.shown(sort = SortOrder.ADDED))
        assertEquals(listOf("1", "2"), timed.shown())
    }

    @Test
    fun onlyListsWithoutAnOrderOfTheirOwnStartByArtist() {
        val byArtist = (Page.Fixed.entries + listOf(Page.Playlist("1"), Page.Artist("a"), Page.Folder("f"))).filter { it.defaultSort == SortOrder.ARTIST }
        assertEquals(listOf<Page>(Page.Fixed.ALL, Page.Fixed.NEVER, Page.Fixed.PHONE), byArtist)
    }

    @Test
    fun summaryShowsCountLengthAndSize() {
        assertEquals("2 / 1:00:05 / 272 MB", songSummary(listOf(track("1").copy(durationMs = 3_600_000L, fileSize = 200_000_000L), track("2").copy(durationMs = 5_000L, fileSize = 71_600_000L))))
        assertEquals("999 MB", sizeText(999_400_000L))
        assertEquals("1.0 GB", sizeText(999_600_000L))
        assertEquals("1.2 GB", sizeText(1_234_000_000L))
    }

    @Test
    fun datesAreTheSameInEveryLanguage() {
        assertEquals("24 Dec 2026", StatsLayout.dayName(LocalDate.parse("2026-12-24"), LocalDate.of(2027, 1, 1)))
        assertEquals("1 May 2026", StatsLayout.dayName(LocalDate.parse("2026-05-01"), LocalDate.of(2027, 1, 1)))
    }

    @Test
    fun groupsAreFilteredByTheirNames() {
        val artists = groupArtists(listOf(track("1", artist = "Ado", title = "Largo"), track("2", artist = "Aimer")))
        assertEquals(listOf("Ado"), filterArtists(artists, "ado").map { it.name })
        assertEquals(emptyList<String>(), filterArtists(artists, "largo").map { it.name })
        val albums = TrackGrouping.groupAlbums(listOf(track("1", artist = "Ado", album = "Zanmu"), track("2", artist = "Aimer", album = "Walpurgis")))
        assertEquals(listOf("Zanmu"), filterAlbums(albums, "ado zan").map { it.key.name })
        val folders = listOf(FolderEntry("FLAC", 2), FolderEntry("Opus", 1))
        assertEquals(listOf(folders[1]), filterFolders(folders, "op"))
        assertSame(folders, filterFolders(folders, ""))
    }

    @Test
    fun waveBarsFitTheWidthAndKeepThePeaks() {
        assertEquals(25, waveBars(null, 100f).size)
        assertEquals(setOf(0.25f), waveBars(emptyList(), 100f).toSet())
        assertEquals(1, waveBars(null, 2.5f).size)
        assertEquals(0, waveBars(null, 2f).size)
        assertEquals(listOf(0.9f, 1f), waveBars(listOf(0.1f, 0.9f, 1.4f, 0.2f), 6.5f).toList())
        assertEquals(listOf(0.3f, 0.3f, 0.8f), waveBars(listOf(0.3f, 0.8f), 10.5f).toList())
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

        val files = listOf(track("b", relPath = "x/02.flac"), track("c", relPath = "X/03.flac"), track("a", relPath = "x/01.flac"))
        assertEquals(listOf("a", "b"), listFolder(files, "x").tracks.map { it.id })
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

    @Test
    fun aSongWithSeveralArtistsIsInTheGroupOfEach() {
        val songs = listOf(track("1", artist = "Imagine Dragons & Ado"), track("2", artist = "Ado"), track("3", artist = "ADO"), track("4", artist = "Ado"))
        val groups = groupArtists(songs)
        assertEquals(listOf("Ado", "Imagine Dragons"), groups.map { it.name })
        // The cover comes from the first one.
        assertEquals(listOf("2", "3", "4", "1"), groups.first().tracks.map { it.id })
        assertEquals(listOf("1"), groups.last().tracks.map { it.id })
        for (group in groups) assertEquals(group.tracks, artistSongs(songs, group.name))
        assertEquals(listOf("1"), artistSongs(songs, "Imagine Dragons & Ado").map { it.id })
    }
}
