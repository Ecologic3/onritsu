package app.onritsu.android.data

import app.onritsu.android.data.MusicRepository.Companion.normalized
import app.onritsu.android.data.api.DailyPlaysDto
import app.onritsu.android.data.api.StatsResponseDto
import app.onritsu.android.data.api.TopArtistStatDto
import app.onritsu.android.data.db.PlayEventEntity
import app.onritsu.android.data.local.ImportedFiles
import app.onritsu.android.data.local.LocalScanner
import app.onritsu.android.data.local.LocalTagEdit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class LibraryLogicTest {
    // Playlists and favorites

    @Test
    fun keptEntriesStayBehindTheSongTheyFollowed() {
        val merged = mergePlaylistOrder(listOf("L0", "a", "L1", "L2", "b", "L3"), listOf("b", "c", "a")) { it.startsWith("L") }
        assertEquals(listOf("L0", "b", "L3", "c", "a", "L1", "L2"), merged)
        assertEquals(listOf("b"), mergePlaylistOrder(listOf("a", "b"), listOf("b", "b")) { false })
    }

    @Test
    fun favoriteTimesFollowTheServerWithoutMovingFittingOnes() {
        val known = mapOf("a" to 50L, "b" to 40L)
        assertEquals(mapOf("a" to 50L, "b" to 40L), FavoriteOrder.assignTimes(listOf("a", "b"), listOf("a", "b"), known, 100L))
        val moved = FavoriteOrder.assignTimes(listOf("b", "new", "a"), listOf("a", "b", "new"), known, 100L)
        assertEquals(listOf("b", "new", "a"), moved.entries.sortedByDescending { it.value }.map { it.key })
        assertEquals(mapOf("x" to 7L), FavoriteOrder.assignTimes(emptyList(), listOf("x"), mapOf("x" to 7L), 100L))
    }

    // Stats

    private fun play(track: String, listenedMs: Long, skipped: Boolean = false) =
        PlayEventEntity("$track$listenedMs", track, null, 1L, listenedMs, 10_000L, completed = !skipped, skipped = skipped)

    @Test
    fun skippedPlaysDoNotCountAsPlays() {
        val tracks = listOf(localTrack("a", artist = "X"), localTrack("b", artist = "Y")).associateBy { it.id }
        val stats = PlayStats.compute("week", listOf(play("a", 9_000), play("a", 8_000, skipped = true), play("b", 1_000)), tracks)
        assertEquals(2L, stats.totalPlays)
        assertEquals(1L, stats.skippedPlays)
        assertEquals(18_000L, stats.totalListenedMs)
        assertEquals(listOf(1L, 1L), stats.topTracks.map { it.plays })
    }

    @Test
    fun songsThatAreGoneCountNowhere() {
        val tracks = listOf(localTrack("a"), localTrack("gone").copy(missingSince = 1L)).associateBy { it.id }
        val events = listOf(play("a", 9_000), play("gone", 9_000), play("gone", 8_000, skipped = true), play("deleted", 9_000))
        val stats = PlayStats.compute("all", events, tracks)
        assertEquals(1L, stats.totalPlays)
        assertEquals(1L, stats.completedPlays)
        assertEquals(0L, stats.skippedPlays)
        assertEquals(9_000L, stats.totalListenedMs)
        assertEquals(stats.totalPlays, stats.daily.sumOf { it.plays })
    }

    @Test
    fun dailyPlaysFollowTheLocalDay() {
        val tracks = mapOf("a" to localTrack("a"))
        val midnight = 1_766_448_000L // 2025-12-23 00:00 UTC
        val events = listOf(-1_800L, 1_800L, 3_600L).map { play("a", it + 9_000L).copy(startedAt = midnight + it) }
        fun days(zone: String) = PlayStats.compute("week", events, tracks, zone = ZoneId.of(zone)).daily
        assertEquals(listOf(DailyPlaysDto("2025-12-22", 1L), DailyPlaysDto("2025-12-23", 2L)), days("UTC"))
        assertEquals(listOf(DailyPlaysDto("2025-12-23", 3L)), days("Europe/Bratislava"))

        val server = StatsResponseDto(daily = listOf(DailyPlaysDto("2025-12-21", 4L), DailyPlaysDto("2025-12-23", 1L)))
        val merged = PlayStats.merge(server, StatsResponseDto(daily = days("UTC")))
        assertEquals(listOf("2025-12-21" to 4L, "2025-12-22" to 1L, "2025-12-23" to 3L), merged.daily.map { it.day to it.plays })
    }

    @Test
    fun topArtistsCountAllTheirSongsNotJustTheTopOnes() {
        // 15 songs of X are played twice, 40 songs of Y once each.
        val tracks = (List(15) { localTrack("x$it", artist = "X") } + List(40) { localTrack("y$it", artist = "Y") })
            .associateBy { it.id }
        val events = List(15) { listOf(play("x$it", 1_000), play("x$it", 1_001)) }.flatten() + List(40) { play("y$it", 1_000) }
        val stats = PlayStats.compute("all", events, tracks)
        assertEquals(listOf("Y" to 40L, "X" to 30L), stats.topArtists.map { it.artist to it.plays })
        assertTrue(stats.topTracks.all { it.artist == "X" })
    }

    @Test
    fun topArtistsAreCutAndSortedLikeOnTheServer() {
        val artists = List(13) { "A%02d".format(it) }
        val tracks = artists.map { localTrack(it, artist = it) }.associateBy { it.id }
        val events = artists.reversed().map { play(it, 1_000) } + play("A12", 1_001).copy(listenedMs = 0L)
        assertEquals(listOf("A12") + artists.take(11), PlayStats.compute("all", events, tracks).topArtists.map { it.artist })
    }

    @Test
    fun serverAndDevicePlaysAddUp() {
        val server = StatsResponseDto(range = "week", totalPlays = 3L, topArtists = listOf(TopArtistStatDto("X", 3L, 30L)))
        val device = StatsResponseDto(
            range = "week", totalPlays = 2L,
            topArtists = listOf(TopArtistStatDto("X", 1L, 10L), TopArtistStatDto("Y", 1L, 35L)),
        )
        val merged = PlayStats.merge(server, device)
        assertEquals(5L, merged.totalPlays)
        assertEquals(listOf(TopArtistStatDto("X", 4L, 40L), TopArtistStatDto("Y", 1L, 35L)), merged.topArtists)
    }

    @Test
    fun playlistNamesAreAsLongAsOnTheServer() {
        assertEquals("Mix", requirePlaylistName(" Mix "))
        // Counted in characters, not in the two parts some have in memory.
        assertEquals(240, requirePlaylistName("\uD83C\uDFB5".repeat(120)).length)
        for (name in listOf(" ", "x".repeat(121))) assertThrows(UserMessageException::class.java) { requirePlaylistName(name) }
    }

    // Imported and scanned files

    @Test
    fun importedNamesAreSafeAndHaveAnExtension() {
        assertEquals("song.mp3", ImportedFiles.audioFileName("song.mp3", null))
        assertEquals("song.flac", ImportedFiles.audioFileName("song", "audio/flac"))
        assertEquals("passwd.mp3", ImportedFiles.audioFileName("../../etc/passwd", "audio/mpeg"))
        assertEquals("hidden.mp3", ImportedFiles.audioFileName(".hidden.mp3", null))
        assertEquals("a_b_.mp3", ImportedFiles.audioFileName("a:b?.mp3", null))
        assertEquals("notes.pdf", ImportedFiles.audioFileName("notes.pdf", "application/pdf"))
    }

    @Test
    fun anImportNeverReplacesOtherContent() {
        val stored = mapOf("a.mp3" to 1, "a (2).mp3" to 2)
        fun nameFor(content: Int) = ImportedFiles.freeName("a.mp3") { stored[it]?.let { existing -> existing == content } }
        assertEquals("a (3).mp3", nameFor(3))
        assertNull(nameFor(2))
        assertNull(nameFor(1))
        assertEquals("new", ImportedFiles.freeName("new") { null })
    }

    @Test
    fun knowsAudioFilesByExtension() {
        assertTrue(LocalScanner.isAudio("Song.FLAC"))
        assertFalse(LocalScanner.isAudio("cover.jpg"))
        assertFalse(LocalScanner.isAudio("noextension"))
    }

    // Tag edits

    @Test
    fun emptiedFieldsAreClearedByName() {
        val track = localTrack("1", album = "Album").copy(genre = "Pop", year = 1999, trackNumber = 3)
        val edit = LocalTagEdit(" New ", "Artist", album = " ", albumArtist = null, trackNumber = 4, discNumber = 0, year = null, genre = "Pop")
        val patch = MusicRepository.tagPatch(track, edit.normalized())
        assertEquals("New", patch.title)
        assertNull(patch.album)
        assertEquals(4, patch.trackNumber)
        assertEquals("Pop", patch.genre)
        // Album artist and disc number had no value, so there is nothing to clear.
        assertEquals(listOf("album", "year"), patch.clearFields)
    }
}
