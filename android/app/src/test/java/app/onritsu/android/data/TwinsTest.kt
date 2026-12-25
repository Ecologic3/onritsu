package app.onritsu.android.data

import android.net.Uri
import app.onritsu.android.data.db.PlayEventEntity
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.data.local.LocalTagEdit
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Songs that are both on the phone and on the server. */
class TwinsTest : AndroidDataTest() {
    private val server = FakeServer()
    private val repository by lazy { MusicRepository(context, inMemoryDatabase(), server.clientBuilder) }
    private val dao get() = repository.dao
    private val twins by lazy { Twins(repository.db, PlaylistEdits(repository.db) { repository.isServerConnected() }) }

    @After
    fun closeDatabase() = repository.db.close()

    private fun onServer(id: String, title: String = "Song", artist: String = "Band", album: String? = null, ms: Long = 180_000L) {
        server.tracks[id] = FakeServer.Track(id, title, artist = artist, album = album, durationMs = ms)
    }

    private fun onPhone(id: String = "local_1", title: String = "Song", artist: String = "Band", album: String? = null) =
        localTrack(id, title = title, artist = artist, album = album)

    private suspend fun signIn() = repository.loginServer("http://server", "me", "pw").getOrThrow()

    private suspend fun shown() = repository.allTracks.first().map { it.id }

    private suspend fun row(id: String) = dao.getTrackById(id)!!

    private fun play(id: String, trackId: String, remoteId: String? = null, skipped: Boolean = false) = PlayEventEntity(
        id = id, trackId = trackId, remoteTrackId = remoteId, startedAt = 5, listenedMs = 9_000, durationMs = 9_000,
        completed = true, skipped = skipped, synced = true,
    )

    @Test
    fun theSongIsListedOnceAndPlaysTheFileOfThePhone() = runBlocking {
        dao.insertTracks(listOf(onPhone(), onPhone("local_2", "Only here")))
        onServer("a")
        onServer("b", "Only there")
        signIn()

        assertEquals(setOf("remote_a", "remote_b", "local_2"), shown().toSet())
        assertEquals(setOf("remote_a", "local_2"), repository.offlineTracks.first().map { it.id }.toSet())
        assertEquals(Uri.parse(row("local_1").localUri), repository.resolveAudioSourceUri(row("remote_a")))
        assertFalse(row("remote_a").isDownloadable)
        assertFalse(row("remote_a").isKeptFromServer)
        assertEquals("remote_a", repository.findTrack("local_1")!!.id)

        repository.enqueueDownloads(repository.allTracks.first().filter { it.id == "remote_a" })
        assertEquals(0, server.requests.count { it.endsWith("/file") })
    }

    @Test
    fun favoritesPlaysAndPlaylistsMoveToTheServer() = runBlocking {
        dao.insertTracks(listOf(onPhone().copy(isFavorite = true, favoritedAt = 7L, playCount = 1)))
        dao.insertPlayEvents(listOf(play("e1", "local_1"), play("e2", "local_1", skipped = true)))
        onServer("a")
        onServer("b", "Other")
        server.playlists["p"] = FakeServer.Playlist("Mix", mutableListOf("b"))
        signIn()
        val mix = repository.playlists.first().single()
        assertEquals("remote_a", repository.favoriteTracks.first().single().id)
        assertEquals(1, row("remote_a").playCount)

        // A list that was open before the song was found on the server still holds the old row.
        repository.addToPlaylist(mix, listOf(onPhone())).getOrThrow()
        assertEquals(listOf("remote_b", "remote_a"), dao.getPlaylistEntries(mix.id).map { it.trackId })
        repository.recordPlay(onPhone(), 9, 20_000, 180_000, completed = true, skipped = false)
        assertEquals(2, row("remote_a").playCount)

        repository.syncFromServer().getOrThrow()
        assertEquals(listOf("a"), server.favorites)
        assertEquals(listOf("b", "a"), server.playlists["p"]!!.tracks)
        assertEquals(3, server.plays.sumOf { Regex("\"track_id\":\"a\"").findAll(it).count() })
    }

    @Test
    fun aPlaylistOfBothKeepsThePlaceOfThePhonesSong() = runBlocking {
        onServer("a")
        onServer("b", "Other")
        server.playlists["p"] = FakeServer.Playlist("Mix", mutableListOf("b"))
        dao.insertTracks(listOf(onPhone("local_1", "Not yet")))
        signIn()
        val mix = repository.playlists.first().single()
        repository.addToPlaylist(mix, listOf(row("local_1"))).getOrThrow()
        repository.reorderPlaylistTracks(mix, listOf(row("local_1"), row("remote_b"))).getOrThrow()

        onServer("c", "Not yet")
        repository.syncFromServer().getOrThrow()
        assertEquals(listOf("remote_c", "remote_b"), dao.getPlaylistEntries(mix.id).map { it.trackId })
        repository.syncFromServer().getOrThrow()
        assertEquals(listOf("c", "b"), server.playlists["p"]!!.tracks)
    }

    @Test
    fun signingOutGivesEverythingBack() = runBlocking {
        dao.insertTracks(listOf(onPhone()))
        onServer("a")
        signIn()
        repository.toggleFavorite(row("remote_a")).getOrThrow()
        repository.recordPlay(row("remote_a"), 9, 20_000, 180_000, completed = true, skipped = false)
        repository.syncFromServer().getOrThrow()

        for (keepDownloads in listOf(true, false)) {
            repository.disconnectServer(keepDownloads)
            assertEquals(listOf("local_1"), shown())
            val song = row("local_1")
            assertNull(song.twinId)
            assertTrue(song.isFavorite)
            assertEquals(1, song.playCount)
            assertEquals("local_1", dao.getPlaysSince(0).single().trackId)

            server.plays.clear()
            signIn()
            assertEquals(listOf("remote_a"), shown())
            // The server has this play already.
            assertEquals(emptyList<String>(), server.plays)
        }
    }

    @Test
    fun aSongThatLeftTheServerStaysOnThePhone() = runBlocking {
        dao.insertTracks(listOf(onPhone()))
        onServer("a")
        signIn()
        server.tracks.remove("a")
        repository.syncFromServer().getOrThrow()
        assertEquals(listOf("local_1"), shown())
    }

    @Test
    fun aSyncThatBreaksOffHidesNoSong() = runBlocking {
        dao.insertTracks(listOf(onPhone()))
        onServer("a")
        signIn()
        server.tracks.remove("a")
        server.answer = { if (it == "GET /playlists") 500 to """{"error":"internal_error"}""" else null }
        assertTrue(repository.syncFromServer().isFailure)
        assertEquals(listOf("local_1"), shown())
    }

    @Test
    fun aLostFileStreamsAndPairsAgainWhenItReturns() = runBlocking {
        dao.insertTracks(listOf(onPhone()))
        onServer("a")
        signIn()
        val address = Uri.parse(row("local_1").localUri)
        // Noticed by the player before the next scan.
        assertNull(repository.withoutLostFile(row("remote_a"), address)!!.localUri)
        assertEquals("http", repository.resolveAudioSourceUri(row("remote_a"))!!.scheme)

        dao.markTracksMissing(listOf("local_1"), 1L)
        twins.link()
        assertNull(row("remote_a").localUri)
        assertEquals(listOf("remote_a"), shown())

        dao.setLocalFilePresent("local_1", "content://lyrics")
        assertEquals(emptyMap<String, String>(), twins.link())
        assertEquals(address.toString(), row("remote_a").localUri)
        assertEquals("content://lyrics", row("remote_a").lyricsUri)

        // Signed out while the card is out: the plays wait for it.
        dao.insertPlayEvents(listOf(play("e1", "remote_a", "a")))
        dao.markTracksMissing(listOf("local_1"), 1L)
        repository.disconnectServer()
        assertEquals(emptyList<String>(), shown())
        dao.setLocalFilePresent("local_1", null)
        assertEquals(1, row("local_1").playCount)
    }

    @Test
    fun newTagsOnTheServerKeepThePairAndNewTagsInTheFileDoNot() = runBlocking {
        dao.insertTracks(listOf(onPhone()))
        onServer("a")
        signIn()
        onServer("a", "Better title")
        repository.syncFromServer().getOrThrow()
        assertEquals(listOf("Better title"), repository.allTracks.first().map { it.title })

        repository.toggleFavorite(row("remote_a")).getOrThrow()
        dao.updateTags(
            app.onritsu.android.data.db.TagUpdate("local_1", "Another song", "Band", null, null, null, null, null, null, 9L),
        )
        twins.link()
        assertEquals(setOf("remote_a", "local_1"), shown().toSet())
        assertFalse(row("local_1").isFavorite)
        assertNull(row("remote_a").localUri)
    }

    private suspend fun editOnPhone(id: String, change: (LocalTagEdit) -> LocalTagEdit) =
        repository.saveLocalTags(id, change(row(id).tags))

    private fun eventually(what: String, isTrue: suspend () -> Boolean) = runBlocking {
        withTimeoutOrNull(5_000L) { while (!isTrue()) delay(20) } ?: throw AssertionError(what)
    }

    @Test
    fun tagsEditedWhileSignedOutMoveToTheServer() = runBlocking {
        dao.insertTracks(listOf(onPhone(title = "Tidal Wave", artist = "Uploader", album = "Music")))
        onServer("a", "Tidal Wave", "Uploader")
        editOnPhone("local_1") { it.copy(title = "First try") }
        editOnPhone("local_1") { it.copy(title = "Shiawase", artist = "Dion Timmer") }
        signIn()

        assertEquals(listOf("remote_a"), shown())
        eventually("The server got the tags") { server.tracks["a"]!!.title == "Shiawase" && row("local_1").tagsBefore == null }
        // Only what was edited. The phone's idea of the album is not.
        assertEquals("Dion Timmer", server.tracks["a"]!!.artist)
        assertNull(server.tracks["a"]!!.album)
        repository.syncFromServer().getOrThrow()
        assertEquals(listOf("Shiawase"), repository.allTracks.first().map { it.title })
        assertEquals(1, server.patches.size)
    }

    @Test
    fun aRefusedEditEndsAndAnUnreachableServerGetsItLater() = runBlocking {
        dao.insertTracks(listOf(onPhone(), onPhone("local_2", "Other")))
        onServer("a")
        onServer("b", "Other")
        editOnPhone("local_1") { it.copy(title = "Better") }
        var code = 503
        server.answer = { if (it == "PATCH /tracks/a") code to "{}" else null }
        signIn()
        eventually("Asked") { "PATCH /tracks/a" in server.requests }
        repository.syncFromServer().getOrThrow()
        assertEquals(setOf("remote_a", "remote_b"), shown().toSet())
        assertTrue(row("local_1").tagsBefore != null)

        code = 403
        repository.syncFromServer().getOrThrow()
        eventually("Given up") { row("local_1").tagsBefore == null }
        assertEquals(setOf("remote_a", "remote_b"), shown().toSet())
        assertEquals("Song", server.tracks["a"]!!.title)
    }

    @Test
    fun theSameSongIsFoundAgainAfterItsTagsChangedOnTheServer() = runBlocking {
        dao.insertTracks(listOf(onPhone()))
        onServer("a")
        signIn()
        onServer("a", "Better title", "Better band")
        repository.syncFromServer().getOrThrow()
        repository.disconnectServer()
        assertEquals(listOf("local_1"), shown())
        signIn()
        assertEquals(listOf("remote_a"), shown())
        assertEquals("Better title", server.tracks["a"]!!.title)

        // Edited here meanwhile: the title of the server stays, since it is newer than what was edited.
        repository.disconnectServer()
        editOnPhone("local_1") { it.copy(title = "Mine", genre = "Rock") }
        signIn()
        assertEquals(listOf("remote_a"), shown())
        eventually("Sent") { row("local_1").tagsBefore == null }
        assertEquals("Better title", server.tracks["a"]!!.title)
        assertTrue(server.patches.single().contains("\"genre\":\"Rock\""))
    }

    @Test
    fun onlyEditedFieldsAreMerged() {
        val before = LocalTagEdit("Song", "Band", "Album", null, 1, null, 2020, "Pop")
        val edited = before.copy(title = "New", album = null, trackNumber = 2, year = 2021)
        assertEquals(edited, mergeTags(before, edited, before.copy(title = " SONG")))
        val server = LocalTagEdit("Song", "Someone", "Other album", "Various", 7, 3, 2020, null)
        assertEquals(server.copy(title = "New", year = 2021), mergeTags(before, edited, server))
        assertEquals(server, mergeTags(before, before, server))
    }

    @Test
    fun onlyTheSameRecordingMatches() {
        fun remote(id: String, change: (TrackEntity) -> TrackEntity) =
            change(onPhone(id).copy(source = "remote", remoteId = id))

        fun matches(phone: TrackEntity, vararg server: TrackEntity) = TwinMatcher.match(listOf(phone), server.toList())[phone.id]

        val phone = onPhone(title = "Ｓｏｎｇ  Name", artist = "BAND", album = "Album")
        val same = remote("r") { it.copy(title = "song name", artist = "Band", album = "album", durationMs = 181_500L) }
        assertEquals("r", matches(phone, same))
        assertEquals("r", matches(phone, same.copy(album = null)))
        assertNull(matches(phone, same.copy(album = "Live")))
        assertNull(matches(phone, same.copy(durationMs = 183_000L)))
        assertNull(matches(phone.copy(durationMs = 0L), same.copy(durationMs = 0L)))
        assertNull(matches(phone, same.copy(title = "song name (live)")))
        assertEquals("best", matches(phone, same.copy(album = null), same.copy(id = "best")))

        val untagged = phone.copy(artist = "Unknown Artist", fileSize = 5L)
        assertNull(matches(untagged, same.copy(artist = "Unknown Artist", fileSize = 6L)))
        assertEquals("r", matches(untagged, same.copy(artist = "Unknown Artist", fileSize = 5L)))

        // Two copies on the phone stay two entries, one of them with the server's.
        val copy = phone.copy(id = "local_2")
        assertEquals(mapOf("local_1" to "r"), TwinMatcher.match(listOf(phone, copy), listOf(same)))
    }

    @Test
    fun aServerOrAppThatIsTooOldIsNamed() = runBlocking {
        server.apiVersion = 0
        assertEquals("The server is too old for this app", repository.loginServer("http://server", "me", "pw").exceptionOrNull()!!.message)
        assertFalse("POST /auth/login" in server.requests)
        server.apiVersion = 9
        signIn()
        server.minAppApiVersion = 9
        assertEquals("This app is too old for the server", repository.syncFromServer().exceptionOrNull()!!.message)
    }
}
