package app.onritsu.android.data

import app.onritsu.android.data.db.OnritsuDatabase
import app.onritsu.android.data.db.PlayEventEntity
import app.onritsu.android.data.local.LocalFile
import app.onritsu.android.data.local.LocalFileReader
import app.onritsu.android.data.local.LocalLibrary
import app.onritsu.android.data.local.LocalListing
import app.onritsu.android.data.local.LocalSource
import app.onritsu.android.data.local.LocalTags
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LibraryBackupTest : AndroidDataTest() {
    private val old by lazy { inMemoryDatabase() }
    private val new by lazy { inMemoryDatabase() }
    private val prefs by lazy { Prefs(context) }

    @After
    fun closeDatabases() {
        old.close()
        new.close()
    }

    private fun edits(db: OnritsuDatabase) = PlaylistEdits(db) { false }

    private fun backup(db: OnritsuDatabase) = LibraryBackup(db, prefs, edits(db))

    private suspend fun exportOldPhone(): String {
        val dao = old.dao()
        dao.insertTracks(
            listOf(
                localTrack("local_1", title = "One", artist = "X", relPath = "Music/one.mp3", size = 500L),
                localTrack("local_2", title = "Two", artist = "Y", relPath = "Music/two.mp3", size = 600L),
            ),
        )
        dao.setFavorite("local_1", true, 10L, false)
        dao.setFavorite("local_2", true, 20L, false)
        dao.insertPlayEvent(PlayEventEntity("e1", "local_1", null, 1L, 9_000L, 9_000L, completed = true, skipped = false, synced = true))
        val playlist = edits(old).create("Mix")
        edits(old).add(playlist.id, listOf("local_2", "local_1"))
        return LibraryBackup.encode(backup(old).export())
    }

    @Test
    fun everythingArrivesOnAnotherPhone() = runBlocking {
        val text = exportOldPhone()
        val dao = new.dao()
        // The same songs under other ids, one of them retagged, the other one re-encoded.
        dao.insertTracks(
            listOf(
                localTrack("local_a", title = "One (Remaster)", artist = "X", relPath = "Download/one.mp3", size = 500L),
                localTrack("local_b", title = "two", artist = "y", relPath = "Download/2.opus", size = 90L),
            ),
        )
        assertEquals(4, backup(new).import(LibraryBackup.decode(text)))
        assertEquals(listOf("local_b", "local_a"), dao.observeFavoriteTracks().first().map { it.id })
        val playlist = dao.getPlaylists().single()
        assertEquals("Mix", playlist.name)
        assertEquals(listOf("local_b", "local_a"), dao.observePlaylistTracks(playlist.id).first().map { it.id })
        assertEquals(1, dao.getTrackById("local_a")!!.playCount)
    }

    @Test
    fun importingTwiceAddsNothing() = runBlocking {
        val text = exportOldPhone()
        repeat(2) { backup(old).import(LibraryBackup.decode(text)) }
        val dao = old.dao()
        assertEquals(1, dao.getPlaylists().size)
        assertEquals(2, dao.getPlaylistEntries(dao.getPlaylists().single().id).size)
        assertEquals(1, dao.getPlaysSince(0L).size)
        assertEquals(1, dao.getTrackById("local_1")!!.playCount)
        assertEquals(2, dao.getAllTracksWithMissing().size)
    }

    @Test
    fun songsThatArriveLaterGetTheirFavoritesAndPlaylists() = runBlocking {
        backup(new).import(LibraryBackup.decode(exportOldPhone()))
        val dao = new.dao()
        assertEquals(0, dao.observeAllTracks().first().size)

        val file = LocalFile(LocalSource.MEDIA_STORE, "content://media/9", relPath = "Music/one.mp3", size = 500L, modifiedAt = 5L)
        val reader = object : LocalFileReader {
            override fun list(folderUris: Set<String>) = LocalListing(listOf(file), emptySet())

            override fun readTags(file: LocalFile, trackId: String) =
                LocalTags("One", "X", null, null, null, null, null, null, 180_000L, null)
        }
        LocalLibrary(new, reader).scan(emptySet())
        val song = dao.observeAllTracks().first().single()
        assertTrue(song.isFavorite)
        assertEquals(1, song.playCount)
        assertEquals(listOf(song.id), dao.observePlaylistTracks(dao.getPlaylists().single().id).first().map { it.id })
    }

    @Test
    fun theTokenIsNeverExported() = runBlocking {
        prefs.serverUrl = "http://server"
        prefs.username = "someone"
        prefs.bearerToken = "ons_secret"
        assertEquals("ons_secret", prefs.bearerToken)
        val text = exportOldPhone()
        assertTrue(text.contains("someone"))
        assertFalse(text.contains("ons_secret"))
        assertFalse(text.contains("token"))
    }

    @Test
    fun otherFilesAreRefused() {
        for (text in listOf("", "{}", "[1]", "#EXTM3U")) {
            assertThrows(UserMessageException::class.java) { LibraryBackup.decode(text) }
        }
        val newer = """{"format":"onritsu-library","version":2}"""
        assertThrows(UserMessageException::class.java) { LibraryBackup.decode(newer) }
        assertNotNull(LibraryBackup.decode("""{"format":"onritsu-library","version":1,"unknown":true}"""))
    }

    @Test
    fun theTokenIsGoneAfterSigningOutAndRereadAfterARestart() {
        prefs.bearerToken = "first"
        assertEquals("first", Prefs(context).bearerToken)
        prefs.bearerToken = "second"
        assertEquals("second", prefs.bearerToken)
        prefs.clearServerSession()
        assertEquals(null, prefs.bearerToken)
        assertEquals(null, Prefs(context).bearerToken)
    }
}
