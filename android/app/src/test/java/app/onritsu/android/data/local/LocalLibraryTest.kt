package app.onritsu.android.data.local

import app.onritsu.android.data.AndroidDataTest
import app.onritsu.android.data.db.PlaylistEntity
import app.onritsu.android.data.db.PlaylistTrackEntity
import app.onritsu.android.data.db.TrackEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalLibraryTest : AndroidDataTest() {
    private class FakeReader : LocalFileReader {
        var files = listOf<LocalFile>()
        var incomplete = emptySet<String>()
        val opened = mutableListOf<String>()

        override fun list(folderUris: Set<String>) = LocalListing(files, incomplete)

        override fun readTags(file: LocalFile, trackId: String): LocalTags {
            opened += file.uri
            return LocalTags(
                title = file.name.substringBeforeLast('.'), artist = "Artist", albumArtist = null, album = null,
                trackNumber = null, discNumber = null, year = null, genre = null, durationMs = 1_000L, coverPath = null,
            )
        }
    }

    private val db by lazy { inMemoryDatabase() }
    private val dao by lazy { db.dao() }
    private val reader = FakeReader()
    private val library by lazy { LocalLibrary(db, reader) }

    @After
    fun closeDatabase() = db.close()

    private fun mediaFile(id: Int, relPath: String, size: Long = 100L + id, modifiedAt: Long = 10_000L * id) = LocalFile(
        source = LocalSource.MEDIA_STORE,
        uri = "content://media/external/audio/media/$id",
        relPath = relPath,
        size = size,
        modifiedAt = modifiedAt,
    )

    private fun folderFile(tree: String, doc: String, relPath: String, size: Long) = LocalFile(
        source = LocalSource.FOLDER,
        uri = "content://docs/tree/$tree/document/$doc",
        documentKey = "docs|$doc",
        relPath = relPath,
        size = size,
        modifiedAt = 77_000L,
    )

    private suspend fun visible() = dao.observeAllTracks().first()

    private suspend fun scanWith(vararg files: LocalFile): Int {
        reader.opened.clear()
        reader.files = files.toList()
        return library.scan(emptySet())
    }

    private suspend fun likeAndAddToPlaylist(track: TrackEntity) {
        dao.setFavorite(track.id, favorite = true, favoritedAt = 5L, pendingSync = false)
        dao.incrementPlayCount(track.id)
        dao.upsertPlaylist(PlaylistEntity("pl", "local", null, "Mix"))
        dao.upsertPlaylistTracks(listOf(PlaylistTrackEntity("pl", track.id, 0, 1L)))
    }

    private suspend fun assertStillLiked(id: String) {
        val row = visible().single { it.id == id }
        assertTrue(row.isFavorite)
        assertEquals(1, row.playCount)
        assertEquals(listOf(id), dao.observePlaylistTracks("pl").first().map { it.id })
    }

    @Test
    fun onlyNewAndChangedFilesAreOpened() = runBlocking {
        val one = mediaFile(1, "Music/one.mp3")
        val two = mediaFile(2, "Music/two.mp3")
        assertEquals(2, scanWith(one, two))
        assertEquals(2, reader.opened.size)
        assertEquals(2, scanWith(one, two))
        assertEquals(emptyList<String>(), reader.opened)
        assertEquals(3, scanWith(one, two.copy(size = 999L), mediaFile(3, "Music/three.mp3")))
        assertEquals(listOf("content://media/external/audio/media/2", "content://media/external/audio/media/3"), reader.opened.sorted())
    }

    @Test
    fun aRemovedCardHidesSongsAndBringsEverythingBack() = runBlocking {
        val song = mediaFile(1, "Music/one.mp3")
        scanWith(song, mediaFile(2, "Music/two.mp3"))
        val id = visible().single { it.title == "one" }.id
        likeAndAddToPlaylist(visible().single { it.id == id })

        scanWith(mediaFile(2, "Music/two.mp3"))
        assertEquals(listOf("two"), visible().map { it.title })
        assertEquals(emptyList<TrackEntity>(), dao.observeFavoriteTracks().first())
        assertEquals(emptyList<TrackEntity>(), dao.observePlaylistTracks("pl").first())

        scanWith(song, mediaFile(2, "Music/two.mp3"))
        assertEquals(emptyList<String>(), reader.opened)
        assertStillLiked(id)
    }

    @Test
    fun aCardThatComesBackWithNewMediaIdsKeepsFavorites() = runBlocking {
        scanWith(mediaFile(1, "Music/one.mp3", size = 500L))
        val id = visible().single().id
        likeAndAddToPlaylist(visible().single())
        scanWith()
        scanWith(mediaFile(90, "Music/one.mp3", size = 500L))
        assertStillLiked(id)
        assertEquals("content://media/external/audio/media/90", visible().single().localUri)
    }

    @Test
    fun movedAndRenamedFilesKeepTheirTrack() = runBlocking {
        scanWith(mediaFile(1, "Music/one.mp3", size = 500L, modifiedAt = 40_000L))
        val id = visible().single().id
        likeAndAddToPlaylist(visible().single())
        scanWith(mediaFile(2, "Music/Album/one.mp3", size = 500L, modifiedAt = 40_000L))
        assertStillLiked(id)
        scanWith(mediaFile(3, "Music/Album/01 - one.mp3", size = 500L, modifiedAt = 40_000L))
        assertStillLiked(id)
        assertEquals("01 - one", visible().single().title)
    }

    @Test
    fun aReusedMediaIdDoesNotTakeOverAMovedTrack() = runBlocking {
        scanWith(mediaFile(1, "Music/one.mp3", size = 500L))
        val moved = visible().single().id
        scanWith(mediaFile(2, "Other/one.mp3", size = 500L))
        scanWith(mediaFile(2, "Other/one.mp3", size = 500L), mediaFile(1, "Music/new.mp3", size = 900L))
        assertEquals(setOf("one", "new"), visible().map { it.title }.toSet())
        assertNotEquals(moved, visible().single { it.title == "new" }.id)
    }

    @Test
    fun addingAndRemovingAFolderKeepsTheSameTracks() = runBlocking {
        val media = mediaFile(1, "Music/one.mp3", size = 500L)
        val folder = folderFile("Music", "Music%2Fone.mp3", "one.mp3", size = 500L)
        scanWith(media)
        val id = visible().single().id
        likeAndAddToPlaylist(visible().single())
        assertEquals(1, scanWith(media, folder))
        assertStillLiked(id)
        assertEquals(folder.uri, visible().single().localUri)
        assertEquals(1, scanWith(media))
        assertStillLiked(id)
        assertEquals(media.uri, visible().single().localUri)
    }

    @Test
    fun songsOfAnInterruptedListingStayVisible() = runBlocking {
        val tree = "content://docs/tree/Music"
        val file = folderFile("Music", "Music%2Fone.mp3", "one.mp3", size = 500L)
        scanWith(file)
        reader.incomplete = setOf(tree)
        scanWith()
        assertEquals(1, visible().size)
        reader.incomplete = emptySet()
        scanWith()
        assertEquals(0, visible().size)
    }

    @Test
    fun loudnessStaysWithTheRecordingAndGoesWithNewContent() = runBlocking {
        scanWith(mediaFile(1, "Music/one.mp3", size = 500L, modifiedAt = 40_000L))
        val row = visible().single()
        dao.setLoudness(row.id, -3.5, row.fileSize, row.fileModifiedAt)
        scanWith(mediaFile(2, "Music/Album/one.mp3", size = 500L, modifiedAt = 40_000L))
        assertEquals(-3.5, visible().single().replayGainDb!!, 0.0)
        scanWith(mediaFile(2, "Music/Album/one.mp3", size = 600L, modifiedAt = 50_000L))
        assertNull(visible().single().replayGainDb)
        // A result for the old content arrives late.
        dao.setLoudness(row.id, -3.5, row.fileSize, row.fileModifiedAt)
        assertNull(visible().single().replayGainDb)
    }

    @Test
    fun marksMoreFilesMissingThanSqliteAcceptsInOneList() = runBlocking {
        scanWith(*Array(2_200) { mediaFile(it + 1, "Music/$it.mp3") })
        assertEquals(2_200, visible().size)
        scanWith()
        assertEquals(0, visible().size)
    }
}
