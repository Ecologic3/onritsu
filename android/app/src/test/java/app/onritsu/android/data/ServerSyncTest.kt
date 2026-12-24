package app.onritsu.android.data

import app.onritsu.android.data.api.ApiHttpException
import app.onritsu.android.data.db.PlayEventEntity
import app.onritsu.android.data.db.PlaylistEntity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException

class ServerSyncTest : AndroidDataTest() {
    private val db by lazy { inMemoryDatabase() }
    private val dao by lazy { db.dao() }
    private val server = FakeServer()
    private val offline by lazy { OfflineStore(context, server.api, dao) }
    private val edits by lazy { PlaylistEdits(db) { server.api.isConfigured() } }
    private val messages = mutableListOf<String>()
    private val sync by lazy { ServerSync(db, server.api, offline, edits) { messages += it } }

    @Before
    fun addTracks() {
        for (id in listOf("a", "b", "c")) server.tracks[id] = FakeServer.Track(id)
    }

    @After
    fun closeDatabase() = db.close()

    /** Runs [action] once, right before the server answers [request]. */
    private fun duringRequest(request: String, action: suspend () -> Unit) {
        server.onRequest = { path ->
            if (path == request) {
                server.onRequest = {}
                runBlocking { action() }
            }
        }
    }

    private suspend fun outdated() = dao.getTracksBySource("remote").filter { OfflineStore.needsRefresh(it) }

    private suspend fun entries(playlistId: String) = dao.getPlaylistEntries(playlistId).map { it.trackId }

    private suspend fun serverPlaylist(vararg tracks: String): PlaylistEntity {
        server.playlists["p0"] = FakeServer.Playlist("Mix", tracks.toMutableList())
        sync.sync()
        return dao.getPlaylists().single { it.remoteId == "p0" }
    }

    private suspend fun offlineSync() {
        server.reachable = false
        val result = resultOf { sync.pushPlaylistEdits() }
        assertTrue(result.exceptionOrNull() is IOException)
        server.reachable = true
    }

    /** Signs out while the server is still answering [request]. */
    private suspend fun signOutDuring(request: String) = coroutineScope {
        val asked = CompletableDeferred<Unit>()
        server.onRequest = { path ->
            if (path == request) {
                asked.complete(Unit)
                Thread.sleep(300L)
            }
        }
        val result = async(Dispatchers.IO) { resultOf { sync.sync() } }
        asked.await()
        sync.changeSession {
            server.token = null
            dao.deleteAllRemoteTracks()
        }
        result.await()
    }

    @Test
    fun aSyncThatWasRunningAtSignOutBringsNothingBack() = runBlocking {
        for (request in listOf("GET /tracks", "GET /smart-playlists/favorites")) {
            server.token = "token"
            assertEquals("Signed out", signOutDuring(request).exceptionOrNull()?.message)
            assertEquals(emptyList<String>(), dao.getTracksBySource("remote").map { it.id })
        }
        server.onRequest = {}
        server.token = "token"
        assertEquals(3, sync.sync().trackCount)
    }

    @Test
    fun changesAreNotSentAfterSigningOut() = runBlocking {
        sync.sync()
        dao.setFavorite("remote_a", true, 5L, true)
        dao.insertPlayEvent(PlayEventEntity("e1", "remote_a", "a", 1L, 9_000L, 10_000L, completed = true, skipped = false))
        edits.create("Mix")
        server.requests.clear()
        server.token = null
        sync.pushFavorites()
        sync.pushPlays()
        sync.pushPlaylistEdits()
        assertEquals(emptyList<String>(), server.requests)

        server.token = "token"
        sync.sync()
        assertEquals(listOf("a"), server.favorites)
        assertTrue("POST /plays" in server.requests)
        assertEquals(listOf("Mix"), server.playlists.values.map { it.name })
    }

    // Tracks, favorites and plays

    @Test
    fun aFavoriteToggledDuringASyncSurvivesAndReachesTheServer() = runBlocking {
        sync.sync()
        // The track list was already answered without the favorite when the user taps the heart.
        duringRequest("GET /smart-playlists/favorites") { dao.setFavorite("remote_a", true, 5L, true) }
        sync.sync()
        assertTrue(dao.getTrackById("remote_a")!!.isFavorite)
        assertTrue(dao.getTrackById("remote_a")!!.pendingFavoriteSync)

        sync.pushFavorites()
        assertEquals(listOf("a"), server.favorites)
        assertFalse(dao.getTrackById("remote_a")!!.pendingFavoriteSync)
    }

    @Test
    fun aFavoriteChangedWhileItIsBeingSentStaysPending() = runBlocking {
        sync.sync()
        dao.setFavorite("remote_a", true, 5L, true)
        duringRequest("POST /favorites/a") { dao.setFavorite("remote_a", false, 0L, true) }
        sync.pushFavorites()
        assertTrue(dao.getTrackById("remote_a")!!.pendingFavoriteSync)
        sync.pushFavorites()
        assertEquals(emptyList<String>(), server.favorites)
    }

    @Test
    fun aDownloadThatFinishesDuringASyncIsKept() = runBlocking {
        sync.sync()
        duringRequest("GET /smart-playlists/favorites") { offline.download(dao.getTrackById("remote_b")!!) }
        sync.sync()
        assertTrue(File(dao.getTrackById("remote_b")!!.offlinePath!!).isFile)
    }

    @Test
    fun offlineFilesGoWithTheirServerTrack() = runBlocking {
        server.tracks["b"] = FakeServer.Track("b", coverHash = "h1")
        sync.sync()
        offline.download(dao.getTrackById("remote_b")!!)
        val row = dao.getTrackById("remote_b")!!
        val files = listOfNotNull(row.offlinePath, row.coverPath).map { File(it) }
        assertEquals(2, files.count { it.isFile })

        server.tracks.remove("b")
        sync.sync()
        assertNull(dao.getTrackById("remote_b"))
        assertTrue(files.none { it.exists() })
    }

    @Test
    fun aSavedTrackMissingFromTheListingIsOnlyDroppedWhenTheServerConfirmsIt() = runBlocking {
        sync.sync()
        offline.download(dao.getTrackById("remote_b")!!)
        server.unlisted += "b"
        sync.sync()
        assertTrue(File(dao.getTrackById("remote_b")!!.offlinePath!!).isFile)

        server.answer = { if (it == "GET /tracks/b") 404 to """{"error":"audio_file_missing"}""" else null }
        sync.sync()
        assertTrue(File(dao.getTrackById("remote_b")!!.offlinePath!!).isFile)

        server.answer = { if (it == "GET /tracks/b") 404 to """{"error":"track_not_found"}""" else null }
        sync.sync()
        assertNull(dao.getTrackById("remote_b"))
    }

    @Test
    fun aPublicCoverLinkArrivesWithoutANewDownload() = runBlocking {
        sync.sync()
        offline.download(dao.getTrackById("remote_a")!!)
        server.tracks["a"] = server.tracks["a"]!!.copy(publicCoverUrl = "https://covers.example.com/a.jpg")
        sync.sync()
        assertEquals(emptyList<Any>(), outdated())
        assertEquals("https://covers.example.com/a.jpg", dao.getTrackById("remote_a")!!.publicCoverUrl)
    }

    @Test
    fun aChangedFileOrCoverIsReportedForRefreshAndReplaced() = runBlocking {
        server.tracks["a"] = FakeServer.Track("a", size = 100L, coverHash = "old")
        sync.sync()
        offline.download(dao.getTrackById("remote_a")!!)
        sync.sync()
        assertEquals(emptyList<Any>(), outdated())
        val oldCover = File(dao.getTrackById("remote_a")!!.coverPath!!)

        server.tracks["a"] = FakeServer.Track("a", size = 150L, coverHash = "new")
        sync.sync()
        assertEquals(listOf("remote_a"), outdated().map { it.id })
        offline.download(outdated().single())

        val row = dao.getTrackById("remote_a")!!
        assertEquals(150L, File(row.offlinePath!!).length())
        assertEquals("cover-new", File(row.coverPath!!).readText())
        assertFalse(oldCover.exists())
        sync.sync()
        assertEquals(emptyList<Any>(), outdated())
    }

    @Test
    fun removesMoreTracksThanSqliteAcceptsInOneList() = runBlocking {
        repeat(2_500) { server.tracks["t$it"] = FakeServer.Track("t$it") }
        assertEquals(2_503, sync.sync().trackCount)
        server.tracks.keys.removeAll { it.startsWith("t") }
        sync.sync()
        assertEquals(3, dao.getTracksBySource("remote").size)
    }

    @Test
    fun favoritesKeepTheirOrderAcrossSyncs() = runBlocking {
        server.favorites += listOf("c", "a", "b")
        sync.sync()
        val first = dao.observeFavoriteTracks().first()
        assertEquals(listOf("remote_c", "remote_a", "remote_b"), first.map { it.id })
        sync.sync()
        assertEquals(first.map { it.favoritedAt }, dao.observeFavoriteTracks().first().map { it.favoritedAt })
    }

    @Test
    fun playsMadeOfflineCountUntilTheServerHasThem() = runBlocking {
        server.tracks["a"] = FakeServer.Track("a", playCount = 4)
        sync.sync()
        dao.insertPlayEvent(PlayEventEntity("e1", "remote_a", "a", 1L, 9_000L, 10_000L, completed = true, skipped = false))
        dao.insertPlayEvent(PlayEventEntity("e2", "remote_a", "a", 2L, 9_000L, 10_000L, completed = false, skipped = true))
        server.answer = { if (it == "POST /plays") 500 to """{"error":"internal_error"}""" else null }
        sync.sync()
        assertEquals(5, dao.getTrackById("remote_a")!!.playCount)
        assertEquals(2, dao.getUnsyncedRemotePlays().size)

        server.answer = { null }
        sync.sync()
        assertEquals(0, dao.getUnsyncedRemotePlays().size)
        assertEquals(4, dao.getTrackById("remote_a")!!.playCount)
    }

    // Playlists

    @Test
    fun offlineEditsAreReplayedInOrder() = runBlocking {
        val playlist = serverPlaylist("a", "b")
        server.reachable = false
        edits.add(playlist.id, listOf("remote_c"))
        edits.remove(playlist.id, "remote_a")
        edits.reorder(playlist.id, listOf("remote_c", "remote_b"))
        edits.rename(playlist.id, "Renamed")
        val made = edits.create("New")
        edits.add(made.id, listOf("remote_a"))
        assertTrue(resultOf { sync.sync() }.isFailure)
        assertEquals(listOf("remote_c", "remote_b"), entries(playlist.id))

        server.reachable = true
        sync.sync()
        assertEquals(listOf("c", "b"), server.playlists["p0"]!!.tracks)
        assertEquals("Renamed", server.playlists["p0"]!!.name)
        val created = dao.getPlaylistById(made.id)!!
        assertEquals(listOf("a"), server.playlists[created.remoteId]!!.tracks)
        assertEquals(listOf("remote_a"), entries(made.id))
        assertEquals(0, dao.getPlaylistEdits().size)
        assertEquals(2, dao.getPlaylists().size)
    }

    @Test
    fun aSyncDoesNotOverwriteAnEditMadeWhileItRuns() = runBlocking {
        val playlist = serverPlaylist("a", "b")
        duringRequest("GET /playlists/p0") { edits.add(playlist.id, listOf("remote_c")) }
        // The server answers with its own state, which does not have the new track.
        sync.sync()
        assertEquals(listOf("remote_a", "remote_b", "remote_c"), entries(playlist.id))
        sync.sync()
        assertEquals(listOf("a", "b", "c"), server.playlists["p0"]!!.tracks)
        assertEquals(listOf("remote_a", "remote_b", "remote_c"), entries(playlist.id))
    }

    @Test
    fun aDeletedPlaylistDoesNotComeBackBeforeTheServerKnows() = runBlocking {
        val playlist = serverPlaylist("a")
        duringRequest("GET /playlists/p0") { edits.delete(playlist.id) }
        sync.sync()
        assertEquals(0, dao.getPlaylists().size)
        sync.sync()
        assertEquals(0, server.playlists.size)
        assertEquals(0, dao.getPlaylists().size)
    }

    @Test
    fun onDeviceSongsStayInServerPlaylistsAtTheirPlace() = runBlocking {
        dao.insertTracks(listOf(localTrack("local_1")))
        val playlist = serverPlaylist("a", "b")
        edits.add(playlist.id, listOf("local_1"))
        assertEquals(0, dao.getPlaylistEdits().size)
        edits.reorder(playlist.id, listOf("remote_a", "local_1", "remote_b"))
        sync.sync()
        assertEquals(listOf("a", "b"), server.playlists["p0"]!!.tracks)
        assertEquals(listOf("remote_a", "local_1", "remote_b"), entries(playlist.id))

        // Another client adds and removes tracks.
        server.playlists["p0"]!!.tracks += "c"
        server.playlists["p0"]!!.tracks -= "b"
        sync.sync()
        assertEquals(listOf("remote_a", "local_1", "remote_c"), entries(playlist.id))
    }

    @Test
    fun aPlaylistWhoseCreationAnswerGotLostIsNotCreatedTwice() = runBlocking {
        val made = edits.create("Lost")
        server.answer = {
            if (it == "POST /playlists") {
                server.answer = { null }
                server.playlists["px"] = FakeServer.Playlist("Lost")
                throw IOException("connection reset")
            } else {
                null
            }
        }
        assertTrue(resultOf { sync.pushPlaylistEdits() }.isFailure)
        sync.pushPlaylistEdits()
        assertEquals(setOf("px"), server.playlists.keys)
        assertEquals("px", dao.getPlaylistById(made.id)!!.remoteId)
    }

    @Test
    fun aPlaylistDeletedWhileItIsBeingCreatedGoesOnTheServerToo() = runBlocking {
        val made = edits.create("Short")
        duringRequest("POST /playlists") { edits.delete(made.id) }
        sync.pushPlaylistEdits()
        assertEquals(0, server.playlists.size)
        assertEquals(0, dao.getPlaylistEdits().size)
    }

    @Test
    fun aRefusedPlaylistStaysOnTheDeviceAndIsReported() = runBlocking {
        val made = edits.create("Refused")
        edits.add(made.id, listOf("remote_a"))
        server.answer = { if (it == "POST /playlists") 400 to """{"error":"playlist name required"}""" else null }
        sync.pushPlaylistEdits()
        assertEquals("local", dao.getPlaylistById(made.id)!!.source)
        assertEquals(0, dao.getPlaylistEdits().size)
        assertEquals(listOf("Refused: Playlist name required"), messages)
        sync.sync()
        assertEquals(listOf("remote_a"), entries(made.id))
    }

    @Test
    fun repeatedReorderingSendsOnlyTheLastOrder() = runBlocking {
        val playlist = serverPlaylist("a", "b", "c")
        edits.reorder(playlist.id, listOf("remote_b", "remote_a", "remote_c"))
        edits.reorder(playlist.id, listOf("remote_b", "remote_c", "remote_a"))
        offlineSync()
        edits.reorder(playlist.id, listOf("remote_c", "remote_b", "remote_a"))
        server.requests.clear()
        sync.pushPlaylistEdits()
        assertEquals(1, server.requests.count { it == "PUT /playlists/p0/tracks" })
        assertEquals(listOf("c", "b", "a"), server.playlists["p0"]!!.tracks)
    }

    @Test
    fun anOldOrderDoesNotUndoChangesOfAnotherDevice() = runBlocking {
        val playlist = serverPlaylist("a", "b")
        edits.reorder(playlist.id, listOf("remote_b", "remote_a"))
        offlineSync()
        server.tracks["d"] = FakeServer.Track("d")
        server.playlists["p0"]!!.tracks += listOf("c", "d")
        server.playlists["p0"]!!.tracks -= "a"
        sync.sync()
        assertEquals(listOf("b", "c", "d"), server.playlists["p0"]!!.tracks)
        assertEquals(listOf("remote_b", "remote_c", "remote_d"), entries(playlist.id))
    }

    private suspend fun playlistNames() = dao.getPlaylists().map { it.name }

    @Test
    fun theOrderOfPlaylistsReachesTheServerAndSurvivesASync() = runBlocking {
        for (name in listOf("One", "Two", "Three")) server.playlists[name] = FakeServer.Playlist(name)
        sync.sync()
        assertEquals(listOf("One", "Two", "Three"), playlistNames())
        val (one, two, three) = dao.getPlaylists().map { it.id }

        edits.orderPlaylists(listOf(three, one, two))
        offlineSync()
        assertEquals(listOf("Three", "One", "Two"), playlistNames())
        sync.sync()
        assertEquals(listOf("Three", "One", "Two"), server.playlists.keys.toList())
        assertEquals(listOf("Three", "One", "Two"), playlistNames())

        // Changed on another device since.
        val first = server.playlists.remove("Three")!!
        server.playlists["Three"] = first
        sync.sync()
        assertEquals(listOf("One", "Two", "Three"), playlistNames())
    }

    // Session

    @Test
    fun aNewPasswordCountsDeletedKeysAndOlderServersSendNoBody() = runBlocking {
        for ((answer, keys) in listOf(200 to """{"revoked_api_keys":2}""" to 2, 204 to "" to 0)) {
            server.answer = { answer }
            assertEquals(keys, server.api.changePassword("x", "y"))
        }
        server.answer = { 200 to "<html>" }
        val error = resultOf { server.api.playlists() }.exceptionOrNull()!!
        assertEquals("Unexpected server response", error.readableMessage())
    }

    @Test
    fun only401OfTheCurrentTokenEndsTheSession() = runBlocking {
        server.answer = { 403 to """{"error":"invalid_current_password"}""" }
        val wrong = resultOf { server.api.changePassword("x", "y") }.exceptionOrNull() as ApiHttpException
        assertEquals("invalid_current_password", wrong.message)
        assertEquals(0, server.unauthorized)

        // The answer to a request with the old token arrives after signing in again.
        server.answer = {
            server.token = "new"
            401 to """{"error":"unauthorized"}"""
        }
        assertTrue(resultOf { server.api.me() }.isFailure)
        assertEquals(0, server.unauthorized)

        server.answer = { 401 to """{"error":"unauthorized"}""" }
        assertTrue(resultOf { server.api.me() }.isFailure)
        assertEquals(1, server.unauthorized)
    }
}
