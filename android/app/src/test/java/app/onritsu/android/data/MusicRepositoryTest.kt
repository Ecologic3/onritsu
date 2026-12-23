package app.onritsu.android.data

import android.net.Uri
import app.onritsu.android.data.api.UploadFailureDto
import app.onritsu.android.data.local.LocalTagEdit
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/** The whole data layer against [FakeServer]. */
class MusicRepositoryTest : AndroidDataTest() {
    private val server = FakeServer()
    private val address = "http://server"
    private val repository by lazy { MusicRepository(context, inMemoryDatabase(), server.clientBuilder) }
    private val dao get() = repository.dao

    @Before
    fun addTracks() {
        for (id in listOf("a", "b", "c")) server.tracks[id] = FakeServer.Track(id)
    }

    @After
    fun closeDatabase() = repository.db.close()

    private suspend fun signIn(user: String = "me") =
        assertEquals(user, repository.loginServer(address, user, "pw").getOrThrow())

    private suspend fun idle(state: StateFlow<TransferState>) =
        withTimeout(20_000L) { state.first { it.total > 0 && !it.isActive } }

    private fun picked(name: String, content: String = name): Uri =
        Uri.fromFile(File(context.cacheDir, name).apply { writeText(content) })

    @Test
    fun keptDownloadsStayPlayableAndAreTakenOverWithoutAnotherDownload() = runBlocking {
        server.playlists["p1"] = FakeServer.Playlist("Saved", mutableListOf("a", "c"))
        server.playlists["p2"] = FakeServer.Playlist("Not saved", mutableListOf("b"))
        signIn()
        repository.enqueueDownloads(listOf(dao.getTrackById("remote_a")!!))
        idle(repository.downloads)

        repository.disconnectServer(keepDownloads = true)
        assertFalse(repository.isServerConnected())
        assertEquals(listOf("remote_a"), repository.allTracks.first().map { it.id })
        val saved = repository.findTrack("a")!!
        assertEquals("file", repository.resolveAudioSourceUri(saved)!!.scheme)
        val playlist = repository.playlists.first().single()
        assertEquals("Saved", playlist.name)
        assertEquals(listOf("remote_a"), repository.observePlaylistTracks(playlist.id).first().map { it.id })

        server.requests.clear()
        signIn()
        assertEquals(3, repository.allTracks.first().size)
        assertEquals(setOf("Saved", "Not saved"), repository.playlists.first().map { it.name }.toSet())
        assertTrue(File(dao.getTrackById("remote_a")!!.offlinePath!!).isFile)
        assertEquals(0, server.requests.count { it.endsWith("/file") })
        // Nothing was changed on the server by leaving and coming back.
        assertEquals(listOf("a", "c"), server.playlists["p1"]!!.tracks)
    }

    @Test
    fun disconnectingWithoutKeepingRemovesFilesButNotOnDeviceMusic() = runBlocking {
        dao.insertTracks(listOf(localTrack("local_1")))
        signIn()
        repository.enqueueDownloads(repository.allTracks.first())
        assertEquals(3, idle(repository.downloads).done)
        val files = repository.offlineTracks.first().mapNotNull { it.offlinePath }
        assertEquals(3, files.size)

        repository.disconnectServer()
        assertEquals(listOf("local_1"), repository.allTracks.first().map { it.id })
        assertTrue(files.none { File(it).exists() })
        assertNull(repository.prefs.bearerToken)
        assertTrue("POST /auth/logout" in server.requests)
    }

    @Test
    fun anExpiredSessionKeepsDownloadsAndReconnects() = runBlocking {
        signIn()
        repository.enqueueDownloads(listOf(dao.getTrackById("remote_a")!!))
        idle(repository.downloads)
        server.answer = { if (it.startsWith("POST /auth")) null else 401 to """{"error":"unauthorized"}""" }
        assertTrue(repository.syncFromServer().isFailure)
        assertTrue(repository.sessionExpired.value)
        assertTrue(repository.toggleFavorite(dao.getTrackById("remote_b")!!).isSuccess)

        server.answer = { null }
        assertTrue(repository.reconnectServer("pw").isSuccess)
        assertFalse(repository.sessionExpired.value)
        assertTrue(File(dao.getTrackById("remote_a")!!.offlinePath!!).isFile)
        assertEquals(listOf("b"), server.favorites)
    }

    @Test
    fun aWrongPasswordIsNotAnExpiredSession() = runBlocking {
        signIn()
        server.answer = { if (it == "POST /auth/change-password") 403 to """{"error":"invalid_current_password"}""" else null }
        val error = repository.changePassword("x", "y").exceptionOrNull()
        assertEquals("Current password is wrong", error!!.message)
        assertFalse(repository.sessionExpired.value)
    }

    @Test
    fun uploadResultsAreMergedAndKeepTheServersReasons() = runBlocking {
        signIn()
        assertNull(repository.lastUpload.value)
        repository.enqueueUploads("lib", listOf(picked("new.mp3"), picked("known.mp3"), picked("bad.mp3")))
        val result = withTimeout(20_000L) { repository.lastUpload.first { it != null } }!!
        assertEquals(listOf("new.mp3"), result.uploaded)
        assertEquals(listOf("known.mp3"), result.duplicates)
        assertEquals(listOf("bad.mp3"), result.failed)
        assertEquals(listOf(UploadFailureDto("bad.mp3", "unreadable_audio")), result.failedDetails)
    }

    @Test
    fun cancelledUploadsKeepWhatAlreadyArrived() = runBlocking {
        signIn()
        server.onRequest = { if (server.uploads >= 1) Thread.sleep(300L) }
        repository.enqueueUploads("lib", List(12) { picked("$it.mp3") })
        withTimeout(20_000L) { repository.uploads.first { it.done >= 1 } }
        repository.cancelUploads()
        assertFalse(repository.uploads.value.isActive)
        val result = withTimeout(20_000L) { repository.lastUpload.first { it != null } }!!
        assertTrue(result.uploaded.size in 1..11)
        assertEquals(emptyList<String>(), result.failed)
    }

    @Test
    fun playlistChangesReportSuccessAndFailure() = runBlocking {
        signIn()
        val a = dao.getTrackById("remote_a")!!
        val created = repository.createPlaylist("Mix")
        assertNotNull(created.remoteId)
        assertTrue(repository.addTrackToPlaylist(created, a).isSuccess)
        assertEquals("Already in Mix", repository.addTrackToPlaylist(created, a).exceptionOrNull()!!.message)

        server.reachable = false
        assertTrue(repository.addTrackToPlaylist(created, dao.getTrackById("remote_b")!!).isSuccess)
        assertTrue(repository.removeTrackFromPlaylist(created, a).isSuccess)
        server.reachable = true
        assertTrue(repository.syncFromServer().isSuccess)
        assertEquals(listOf("b"), server.playlists[created.remoteId]!!.tracks)

        assertTrue(repository.deletePlaylist(created).isSuccess)
        assertEquals("Playlist no longer exists", repository.deletePlaylist(created).exceptionOrNull()!!.message)
    }

    @Test
    fun aServerTagEditKeepsTheDownloadAndTheFavorite() = runBlocking {
        signIn()
        val track = dao.getTrackById("remote_a")!!
        repository.downloadTrackOffline(track).getOrThrow()
        repository.toggleFavorite(track).getOrThrow()
        server.answer = {
            if (it == "PATCH /tracks/a") {
                200 to """{"id":"a","library_id":"lib","rel_path":"a.opus","file_size":120,"format":"opus",
                    "duration_ms":1000,"title":"Better","artist":"Artist"}"""
            } else {
                null
            }
        }
        val edit = LocalTagEdit("Better", "Artist", null, null, null, null, null, null)
        val row = repository.editServerTags(track, edit, null, null, clearCover = false).getOrThrow()
        assertEquals("Better", row.title)
        assertTrue(row.isFavorite)
        assertTrue(File(row.offlinePath!!).isFile)

        server.answer = { if (it == "PATCH /tracks/a") 409 to """{"error":"library_unavailable"}""" else null }
        val refused = repository.editServerTags(track, edit, null, null, clearCover = false).exceptionOrNull()!!
        assertEquals("Library folder is not available", refused.readableMessage())
    }

    @Test
    fun withoutAServerPlaylistsAreImportedFromTheDeviceLibrary() = runBlocking {
        dao.insertTracks(listOf(localTrack("local_1", relPath = "Music/one.mp3")))
        val result = repository.importM3u8("Mix", "#EXTM3U\nMusic/one.mp3\nMusic/none.mp3").getOrThrow()
        assertEquals(1, result.matched)
        assertEquals(listOf("Music/none.mp3"), result.unmatchedEntries)
        val playlist = repository.playlists.first().single()
        assertEquals("local", playlist.source)
        assertEquals(listOf("local_1"), repository.observePlaylistTracks(playlist.id).first().map { it.id })
    }

    @Test
    fun sharedFilesWithTheSameNameAreBothKept() = runBlocking {
        val first = picked("song.mp3", "one")
        assertEquals(1, repository.importSharedAudioUris(listOf(first)))
        File(first.path!!).writeText("another")
        assertEquals(1, repository.importSharedAudioUris(listOf(first)))
        assertEquals(1, repository.importSharedAudioUris(listOf(first)))
        val stored = File(context.filesDir, "imported_audio").listFiles()!!.associate { it.name to it.readText() }
        assertEquals(mapOf("song.mp3" to "one", "song (2).mp3" to "another"), stored)
        assertEquals(2, repository.allTracks.first().size)
    }
}
