package app.onritsu.android.data

import app.onritsu.android.data.api.ImportReportDto
import app.onritsu.android.data.api.MatchedDto
import app.onritsu.android.data.db.PlaylistEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** An import on a phone without a server. */
class WantedSongsTest : AndroidDataTest() {
    private val db by lazy { inMemoryDatabase() }
    private val dao by lazy { db.dao() }
    private val edits by lazy { PlaylistEdits(db) { false } }
    private val wanted by lazy { WantedSongs(db, edits, Twins(db, edits)) }
    private val end = System.currentTimeMillis() / 1000L - 86_400L

    @Before
    fun addSongs() = runBlocking {
        dao.insertTracks(listOf(localTrack("glass", "Glass", "Vela", durationMs = 100_000L), localTrack("copper", "Copper", "Vela")))
    }

    @After
    fun closeDatabase() = db.close()

    /** Two songs that are there and two that are not, with a playlist of all in this order. */
    private fun export() = LibraryImport(
        songs = listOf(
            listOf("Glass", "Vela", "Clear"),
            listOf("Copper - Remastered 2011", "Vela", null),
            listOf("Iron", "Vela", null),
            listOf("Zinc", "Vela", null),
        ),
        playlists = listOf(ImportedPlaylist("Metal", listOf(2, 0, 3, 1))),
        favorites = listOf(3, 0),
        plays = listOf(
            longArrayOf(0, end, 95_000, 0),
            longArrayOf(0, end + 600, 20_000, 0),
            longArrayOf(3, end, 170_000, 0),
            longArrayOf(3, end + 60, 90_000, 1),
            longArrayOf(3, end + 120, 90_000, 2),
            longArrayOf(2, end, 90_000, 0),
            longArrayOf(0, 5, 90_000, 1),
        ),
    )

    private suspend fun playlist(): PlaylistEntity = dao.getPlaylists().single()

    private suspend fun entries() = dao.observePlaylistTracks(playlist().id).first().map { it.title }

    private suspend fun missing(playlistId: String? = null) = dao.observeWantedSongs(playlistId).first()

    private suspend fun favorites() = dao.observeFavoriteTracks().first().map { it.title }

    @Test
    fun missingSongsKeepTheirPlaceUntilTheyAreThere() = runBlocking {
        assertEquals(ImportReportDto(1, MatchedDto(2, 4), MatchedDto(2, 6)), wanted.import(export()))
        assertEquals(listOf("Glass", "Copper"), entries())
        assertEquals(listOf("Iron", "Zinc"), missing(playlist().id).map { it.title })
        assertEquals(listOf(Triple("Zinc", 2, true), Triple("Iron", 1, false)), missing().map { Triple(it.title, it.plays, it.isFavorite) })
        assertEquals(listOf("Glass"), favorites())
        val glass = dao.getPlaysSince(0L).filter { it.trackId == "glass" }
        assertEquals(listOf(false to true, true to false), glass.map { it.completed to it.skipped })
        assertEquals(1, dao.getTrackById("glass")!!.playCount)

        edits.reorder(playlist().id, listOf("copper", "glass"))
        dao.insertTracks(listOf(localTrack("iron", "Iron", "VELA"), localTrack("zinc", "Zinc", "Vela", durationMs = 180_000L)))
        wanted.fill()
        assertEquals(listOf("Iron", "Copper", "Glass", "Zinc"), entries())
        assertEquals(listOf("Zinc", "Glass"), favorites())
        assertEquals(emptyList<WantedSong>(), missing())
        assertEquals(emptyList<Any>(), dao.getWantedTracks())
        assertEquals(2, dao.getTrackById("zinc")!!.playCount)
        // Its length shows that nearly all of it was played.
        val zinc = dao.getPlaysSince(0L).filter { it.trackId == "zinc" }
        assertEquals(listOf(false to true, true to false, true to false), zinc.map { it.completed to it.skipped })

        // The same data again changes nothing, also not for a renamed playlist.
        edits.rename(playlist().id, "Heavy")
        assertEquals(MatchedDto(4, 4), wanted.import(export()).songs)
        assertEquals(listOf("Iron", "Copper", "Glass", "Zinc"), entries())
        assertEquals(6, dao.getPlaysSince(0L).size)
        assertEquals(2, dao.getTrackById("zinc")!!.playCount)
    }

    @Test
    fun aListThatKnowsHowPlaysEndedCorrectsTheOther() = runBlocking {
        val minute = end / 60 * 60
        fun plays(vararg plays: LongArray) = LibraryImport(listOf(listOf("Glass", "Vela", null)), emptyList(), emptyList(), plays.toList())
        val short = longArrayOf(0, minute, 60_000, 0)
        val full = longArrayOf(0, minute + 41, 60_000, PLAY_SKIPPED)
        for (data in listOf(plays(short), plays(full), plays(short), plays(short, full))) {
            assertEquals(MatchedDto(1, 1), wanted.import(data).plays)
        }
        assertTrue(dao.getPlaysSince(0L).single().skipped)
        assertEquals(0, dao.getTrackById("glass")!!.playCount)
    }

    @Test
    fun aSongCanBeChosenWhateverItsNameIs() = runBlocking {
        wanted.import(export())
        dao.insertTracks(listOf(localTrack("other", "Something else", "Nobody")))
        val iron = missing().first { it.title == "Iron" }
        wanted.take(iron.id, "other")
        assertEquals(listOf("Something else", "Glass", "Copper"), entries())
        assertEquals(1, dao.getTrackById("other")!!.playCount)
        // It is there already.
        wanted.take(iron.id, "glass")
        assertEquals(listOf("Something else", "Glass", "Copper"), entries())
    }

    @Test
    fun removedSongsLeaveNothingButTheirPlays() = runBlocking {
        wanted.import(export())
        val zinc = missing().first { it.title == "Zinc" }
        wanted.remove(zinc.id, playlist().id)
        assertEquals(listOf("Iron"), missing(playlist().id).map { it.title })
        assertEquals(listOf("Zinc", "Iron"), missing().map { it.title })
        wanted.remove(zinc.id, null)
        assertEquals(listOf("Iron"), missing().map { it.title })
        assertNotNull(dao.getTrackById(zinc.id))

        val bare = LibraryImport(listOf(listOf("Tin", "Vela", null)), emptyList(), listOf(0), emptyList())
        wanted.import(bare)
        val tin = missing().first { it.title == "Tin" }
        wanted.remove(tin.id, null)
        assertNull(dao.getTrackById(tin.id))
    }

    @Test
    fun aSongOfTheServerTakesThePlaceToo() = runBlocking {
        wanted.import(export())
        dao.insertTracks(
            listOf(localTrack("${REMOTE_ID_PREFIX}7", "Zinc", "Vela").copy(source = "remote", remoteId = "7", localUri = null, playCount = 5)),
        )
        wanted.fill()
        val zinc = dao.getTrackById("${REMOTE_ID_PREFIX}7")!!
        assertEquals(listOf(true, true, 7), listOf(zinc.isFavorite, zinc.pendingFavoriteSync, zinc.playCount))
        // The server hears of the plays with the next sync.
        assertEquals(3, dao.getUnsyncedRemotePlays().size)
        assertEquals(listOf("Glass", "Zinc", "Copper"), entries())
    }

    @Test
    fun aBackupBringsThemToAnotherPhone() = runBlocking {
        wanted.import(export())
        val prefs = Prefs(context)
        val text = LibraryBackup.encode(LibraryBackup(db, prefs, edits).export())
        val other = inMemoryDatabase()
        val otherEdits = PlaylistEdits(other) { false }
        LibraryBackup(other, prefs, otherEdits).import(LibraryBackup.decode(text))
        assertEquals(listOf("Zinc", "Iron"), other.dao().observeWantedSongs(null).first().map { it.title })
        other.dao().insertTracks(listOf(localTrack("zinc", "Zinc", "Vela")))
        WantedSongs(other, otherEdits, Twins(other, otherEdits)).fill()
        assertTrue(other.dao().getTrackById("zinc")!!.isFavorite)
        assertFalse(other.dao().observeWantedSongs(null).first().any { it.title == "Zinc" })
        other.close()
    }
}
