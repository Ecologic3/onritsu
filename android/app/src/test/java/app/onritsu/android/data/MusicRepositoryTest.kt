package app.onritsu.android.data

import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import app.onritsu.android.data.local.LocalTagEdit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkInfo
import org.robolectric.shadows.ShadowSystemClock
import java.io.File
import java.net.ConnectException
import java.time.Duration
import java.util.Collections
import java.util.concurrent.CountDownLatch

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
    fun changesOnTheServerShowWhenTheAppIsOpenedAgain() = runBlocking {
        signIn()
        server.tracks["a"] = server.tracks["a"]!!.copy(title = "Edited elsewhere")
        ShadowSystemClock.advanceBy(Duration.ofMinutes(20))
        repository.refreshOnReturn()
        withTimeout(5_000L) { while (dao.getTrackById("remote_a")!!.title != "Edited elsewhere") delay(20) }

        // Not again at once.
        server.requests.clear()
        repository.refreshOnReturn()
        delay(200)
        assertFalse("GET /tracks" in server.requests)
    }

    @Test
    fun aSongWithoutLoudnessAsksTheServerForIt() = runBlocking {
        signIn()
        val row = dao.getTrackById("remote_a")!!
        assertNull(row.replayGainDb)
        assertNull(repository.askForLoudness(row))

        server.answer = { key ->
            if (key != "GET /tracks/a") null else {
                200 to """{"id":"a","library_id":"lib","rel_path":"a.opus","file_size":100,"format":"opus",
                    "duration_ms":1000,"title":"a","artist":"Artist","replay_gain_db":-6.5}"""
            }
        }
        assertEquals(-6.5, repository.askForLoudness(row)!!.replayGainDb!!, 0.0)
        assertEquals(-6.5, dao.getTrackById("remote_a")!!.replayGainDb!!, 0.0)
        server.reachable = false
        assertNull(repository.askForLoudness(dao.getTrackById("remote_b")!!))
    }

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
        server.answer = { if (it.startsWith("POST /auth") || it == "GET /health") null else 401 to """{"error":"unauthorized"}""" }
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
        assertEquals("Wrong current password", error!!.readableMessage())
        assertFalse(repository.sessionExpired.value)
    }

    private suspend fun finishedUploads(count: Int) =
        withTimeout(20_000L) { repository.uploadRows.first { rows -> rows.size == count && rows.all { it.state.isFinal } } }

    @Test
    fun everyUploadedFileHasItsStateAndTheServersReason() = runBlocking {
        signIn()
        repository.enqueueUploads("lib", listOf(picked("new.mp3"), picked("known.mp3"), picked("bad.mp3")))
        val rows = finishedUploads(3)
        assertEquals(listOf("new.mp3", "known.mp3", "bad.mp3"), rows.map { it.name })
        assertEquals(listOf(UploadState.ADDED, UploadState.DUPLICATE, UploadState.FAILED), rows.map { it.state })
        assertEquals(listOf(null, null, "Not readable as audio"), rows.map { it.error })
        assertEquals("1 song added, 1 already in library, 1 failed", uploadSummary(rows))

        // The next batch starts a new list.
        idle(repository.uploads)
        repository.enqueueUploads("lib", listOf(picked("other.mp3")))
        assertEquals(listOf("other.mp3"), finishedUploads(1).map { it.name })
    }

    @Test
    fun cancelledUploadsKeepWhatAlreadyArrived() = runBlocking {
        signIn()
        server.onRequest = { if (server.uploads >= 1) Thread.sleep(300L) }
        repository.enqueueUploads("lib", List(12) { picked("$it.mp3") })
        withTimeout(20_000L) { repository.uploads.first { it.done >= 1 } }
        repository.cancelUploads()
        assertFalse(repository.uploads.value.isActive)
        val states = finishedUploads(12).groupingBy { it.state }.eachCount()
        assertTrue(states[UploadState.ADDED]!! in 1..11)
        assertEquals(12, states[UploadState.ADDED]!! + states[UploadState.CANCELLED]!!)
    }

    @Test
    fun aPlaylistFileIsReadWithItsName() = runBlocking {
        val (name, content) = repository.readPlaylistFile(picked("Road trip.m3u8", "\uFEFF#EXTM3U\r\na.opus\r\n")).getOrThrow()
        assertEquals("Road trip", name)
        assertEquals("#EXTM3U\na.opus\n", content)
        assertTrue(repository.readPlaylistFile(Uri.fromFile(File(context.cacheDir, "gone.m3u8"))).isFailure)
    }

    @Test
    fun playlistChangesReportSuccessAndFailure() = runBlocking {
        signIn()
        val a = dao.getTrackById("remote_a")!!
        val created = repository.createPlaylist("Mix").getOrThrow()
        assertNotNull(created.remoteId)
        assertEquals(1, repository.addToPlaylist(created, listOf(a)).getOrThrow())
        assertEquals(0, repository.addToPlaylist(created, listOf(a)).getOrThrow())

        server.reachable = false
        assertEquals(1, repository.addToPlaylist(created, listOf(a, dao.getTrackById("remote_b")!!)).getOrThrow())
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
        repository.enqueueDownloads(listOf(track))
        idle(repository.downloads)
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
        assertEquals("Library folder unavailable", refused.readableMessage())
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
        assertEquals(SharedImport(1, 0, 0), repository.importSharedAudioUris(listOf(first)))
        File(first.path!!).writeText("another")
        assertEquals(SharedImport(1, 0, 0), repository.importSharedAudioUris(listOf(first)))
        assertEquals(SharedImport(0, 1, 0), repository.importSharedAudioUris(listOf(first)))
        val stored = File(context.filesDir, "imported_audio").listFiles()!!.associate { it.name to it.readText() }
        assertEquals(mapOf("song.mp3" to "one", "song (2).mp3" to "another"), stored)
        assertEquals(2, repository.allTracks.first().size)
    }

    @Suppress("DEPRECATION")
    private fun network(isWifi: Boolean) {
        val type = if (isWifi) ConnectivityManager.TYPE_WIFI else ConnectivityManager.TYPE_MOBILE
        val info = ShadowNetworkInfo.newInstance(android.net.NetworkInfo.DetailedState.CONNECTED, type, 0, true, android.net.NetworkInfo.State.CONNECTED)
        shadowOf(context.getSystemService(ConnectivityManager::class.java)).setActiveNetworkInfo(info)
    }

    private suspend fun kept() = dao.getTracksBySource("remote").filter { it.isKeptFromServer }.mapTo(HashSet()) { it.remoteId }

    private suspend fun awaitKept(vararg ids: String) =
        withTimeout(10_000L) { while (kept() != ids.toSet() || repository.downloads.value.isActive) delay(20) }

    @Test
    fun allSongsAreKeptOnWifiAndSoAreNewOnes() = runBlocking {
        val jobs = context.getSystemService(JobScheduler::class.java)
        val messages = Collections.synchronizedList(mutableListOf<Notice>())
        val listening = launch(Dispatchers.Default) { repository.messages.collect { messages += it } }
        network(isWifi = false)
        signIn()
        withTimeout(5_000L) { while (Notice("Waiting for Wi-Fi") !in messages) { repository.setKeepAll(true); delay(50) } }
        repository.syncFromServer().getOrThrow()
        delay(200)
        assertEquals(emptySet<String>(), kept())
        assertNotNull(jobs.getPendingJob(1_800_000_003))

        network(isWifi = true)
        repository.setKeepAll(true)
        awaitKept("a", "b", "c")
        withTimeout(5_000L) { while (Notice("Kept on phone: 3") !in messages) delay(20) }

        // Nobody asked for these, so nobody hears about them.
        messages.clear()
        server.tracks["d"] = FakeServer.Track("d")
        repository.syncFromServer().getOrThrow()
        awaitKept("a", "b", "c", "d")

        // Cancelled until the app starts again or the switch is turned on again.
        repository.cancelDownloads()
        server.tracks["e"] = FakeServer.Track("e")
        repository.syncFromServer().getOrThrow()
        delay(200)
        assertFalse("e" in kept())
        assertEquals(emptyList<Notice>(), messages.toList())

        repository.setKeepAll(false)
        assertNull(jobs.getPendingJob(1_800_000_003))
        repository.syncFromServer().getOrThrow()
        delay(200)
        assertEquals(setOf("a", "b", "c", "d"), kept())

        repository.setKeepAll(true)
        awaitKept("a", "b", "c", "d", "e")
        repository.disconnectServer(keepDownloads = true)
        assertFalse(repository.prefs.keepAll)
        assertNull(jobs.getPendingJob(1_800_000_003))
        listening.cancel()
    }

    @Test
    fun songsAreSyncedOverMobileDataWhenThatIsAllowed() = runBlocking {
        val jobs = context.getSystemService(JobScheduler::class.java)
        fun waitsForWifi() =
            jobs.getPendingJob(1_800_000_003)!!.requiredNetwork!!.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        network(isWifi = false)
        signIn()
        repository.setKeepAll(true)
        val song = File(context.filesDir, "imported_audio/Copper.mp3").apply { parentFile!!.mkdirs() }.apply { writeText("copper") }
        repository.addStored(Uri.fromFile(song))
        repository.syncFromServer().getOrThrow()
        delay(200)
        assertEquals(emptySet<String>(), kept())
        assertEquals(0, server.uploads)
        assertTrue(waitsForWifi())

        repository.setSyncOnMobileData(true)
        awaitKept("a", "b", "c")
        withTimeout(10_000L) { while (server.uploads != 1) delay(20) }
        assertFalse(waitsForWifi())

        repository.setSyncOnMobileData(false)
        assertTrue(waitsForWifi())
        server.tracks["d"] = FakeServer.Track("d")
        repository.syncFromServer().getOrThrow()
        delay(200)
        assertFalse("d" in kept())
    }

    private fun fileRequests() = server.requests.count { it.endsWith("/file") }

    private suspend fun keepAllOf(count: Int) {
        network(isWifi = true)
        repeat(count) { server.tracks["s$it"] = FakeServer.Track("s$it") }
        signIn()
        server.requests.clear()
    }

    @Test
    fun aServerThatIsGoneIsNotAskedForEverySong() = runBlocking {
        keepAllOf(40)
        server.onRequest = { if (it.endsWith("/file")) throw ConnectException("refused") }
        repository.setKeepAll(true)
        withTimeout(20_000L) { while (repository.downloads.value.failed != server.tracks.size) delay(20) }
        assertTrue("${fileRequests()} requests", fileRequests() <= 9)
        assertTrue(repository.hasUnfinishedKeeping())
        assertFalse(repository.hasUnfinishedDownloads())

        server.onRequest = {}
        repository.syncFromServer().getOrThrow()
        awaitKept(*server.tracks.keys.toTypedArray())
        assertFalse(repository.hasUnfinishedKeeping())

        // Nothing is asked for with an expired session either.
        server.tracks["new"] = FakeServer.Track("new")
        server.answer = { if (it.startsWith("POST /auth") || it == "GET /health") null else 401 to """{"error":"unauthorized"}""" }
        assertTrue(repository.syncFromServer().isFailure)
        server.requests.clear()
        assertFalse(repository.runTransfers { _, _ -> })
        assertEquals(0, fileRequests())
    }

    @Test
    fun theLoginPageOfAPublicWifiIsNotASong() = runBlocking {
        keepAllOf(0)
        server.contentType = "text/html; charset=utf-8"
        repository.setKeepAll(true)
        withTimeout(30_000L) { while (repository.downloads.value.failed != 3) delay(20) }
        assertEquals(emptySet<String>(), kept())
        server.contentType = "application/json"
        repository.syncFromServer().getOrThrow()
        awaitKept("a", "b", "c")
    }

    @Test
    fun keepingAllSongsTakesNoMobileDataForChangedOnes() = runBlocking {
        keepAllOf(0)
        repository.setKeepAll(true)
        awaitKept("a", "b", "c")
        server.tracks.replaceAll { _, track -> track.copy(size = 200L) }
        network(isWifi = false)
        server.requests.clear()
        repository.syncFromServer().getOrThrow()
        delay(300)
        assertEquals(0, fileRequests())
        network(isWifi = true)
        repository.syncFromServer().getOrThrow()
        withTimeout(10_000L) { while (fileRequests() != 3 || repository.downloads.value.isActive) delay(20) }

        // The ones that were picked are worth it, also when they were in the queue already.
        server.tracks["d"] = FakeServer.Track("d")
        server.tracks["e"] = FakeServer.Track("e")
        val isWaiting = CountDownLatch(1)
        server.onRequest = { if (it.endsWith("/file")) isWaiting.await() }
        server.tracks.putAll(listOf("f", "g", "h").map { it to FakeServer.Track(it) })
        repository.syncFromServer().getOrThrow()
        withTimeout(5_000L) { while (repository.downloads.value.total != 5) delay(20) }
        repository.enqueueDownloads(dao.getTracksBySource("remote").filter { it.remoteId == "h" })
        network(isWifi = false)
        isWaiting.countDown()
        withTimeout(10_000L) { while (repository.downloads.value.isActive) delay(20) }
        assertTrue("h" in kept())
        assertFalse("g" in kept())
        assertTrue(repository.hasUnfinishedKeeping())
    }

    @Test
    fun turnedOffAtOnceNothingIsKept() = runBlocking {
        keepAllOf(500)
        repository.setKeepAll(true)
        repository.setKeepAll(false)
        delay(500)
        assertEquals(0, repository.downloads.value.total)
        assertEquals(0, fileRequests())
    }

    @Test
    fun aServerThatGoesAwayIsAskedOnceAboutMissingSongs() = runBlocking {
        keepAllOf(20)
        repository.enqueueDownloads(repository.allTracks.first())
        idle(repository.downloads)
        server.unlisted += server.tracks.keys
        server.requests.clear()
        server.onRequest = { if (Regex("GET /tracks/[^/]+").matches(it)) throw ConnectException("refused") }
        repository.syncFromServer()
        assertEquals(1, server.requests.count { Regex("GET /tracks/[^/]+").matches(it) })
        assertEquals(23, repository.allTracks.first().size)
    }

    @Test
    fun theListOfWaitingSongsIsWrittenNowAndThen() {
        val waiting = WaitingSongs(context, "test")
        waiting.add(List(100) { "$it" })
        fun saved() = WaitingSongs(context, "test").all().size
        assertEquals(100, saved())
        repeat(3) { waiting.remove(listOf("$it")) }
        assertEquals(97, waiting.all().size)
        assertEquals(100, saved())
        repeat(100) { waiting.remove(listOf("$it")) }
        assertEquals(0, saved())
        waiting.add(listOf("x", "y"))
        waiting.remove(listOf("x"))
        assertEquals(1, saved())
    }

    @Test
    fun aSongFetchedOnThisPhoneAlsoGoesToTheServer() = runBlocking {
        val jobs = context.getSystemService(JobScheduler::class.java)
        val folder = File(context.filesDir, "imported_audio/Vela/Tide").apply { mkdirs() }
        suspend fun fetched(name: String) =
            repository.addStored(Uri.fromFile(File(folder, name).apply { writeText(name) }))!!
        suspend fun awaitUploads(count: Int) =
            withTimeout(10_000L) { while (server.uploads != count || repository.hasServerWork()) delay(20) }

        // Without a server it is just a song on this phone, also after signing in to one later.
        fetched("Before.mp3")
        assertFalse(repository.hasServerWork())
        network(isWifi = true)
        signIn()
        fetched("Glass.mp3")
        awaitUploads(1)
        assertTrue(server.uploaded.single(), Regex("name=\"subfolder\"[\\s\\S]*?Vela/Tide\r\n").containsMatchIn(server.uploaded.single()))
        assertTrue("Glass.mp3" in server.uploaded.single())

        // Out of reach, then on mobile data: it waits, and a job looks after it.
        server.reachable = false
        val waiting = fetched("Copper.mp3")
        assertNotNull(jobs.getPendingJob(1_800_000_003))
        network(isWifi = false)
        server.reachable = true
        repository.syncFromServer().getOrThrow()
        delay(200)
        assertEquals(1, server.uploads)
        assertEquals(setOf(waiting), WaitingSongs(context, WaitingSongs.UPLOADS).all())
        network(isWifi = true)
        repository.syncFromServer().getOrThrow()
        awaitUploads(2)

        // Refused for good, and said once.
        val messages = Collections.synchronizedList(mutableListOf<Notice>())
        val listening = launch(Dispatchers.Default) { repository.messages.collect { messages += it } }
        fetched("bad.mp3")
        withTimeout(5_000L) { while (Notice("bad.mp3: Not readable as audio", isError = true) !in messages) delay(20) }
        assertFalse(repository.hasServerWork())
        listening.cancel()

        // Never into somebody else's library, and not when it is turned off.
        server.isLibraryOwn = false
        fetched("Shared.mp3")
        withTimeout(5_000L) { while (repository.hasServerWork()) delay(20) }
        server.isLibraryOwn = true
        repository.setUploadNewSongs(false)
        fetched("Off.mp3")
        repository.syncFromServer().getOrThrow()
        delay(200)
        assertEquals(2, server.uploads)
    }

    @Test
    fun aSongIsNotSentOverMobileDataWhenTheWifiGoesMeanwhile() = runBlocking {
        network(isWifi = true)
        signIn()
        server.onRequest = { if (it.endsWith("/upload")) network(isWifi = false) }
        server.answer = { if (it.endsWith("/upload")) 503 to "{}" else null }
        val song = File(context.filesDir, "imported_audio/Copper.mp3").apply { parentFile!!.mkdirs() }.apply { writeText("copper") }
        val id = repository.addStored(Uri.fromFile(song))!!
        withTimeout(5_000L) { while (server.requests.toList().none { it.endsWith("/upload") }) delay(20) }
        server.answer = { null }

        // The next attempt is due after two seconds.
        withTimeout(10_000L) { repository.uploads.first { !it.isActive } }
        assertEquals(0, server.uploads)
        assertEquals(setOf(id), WaitingSongs(context, WaitingSongs.UPLOADS).all())
        server.onRequest = {}
        network(isWifi = true)
        repository.syncFromServer().getOrThrow()
        withTimeout(10_000L) { while (server.uploads != 1 || repository.hasServerWork()) delay(20) }
    }

    @Test
    fun transfersKeepAJobGoingUntilNothingIsLeft() = runBlocking {
        signIn()
        val scheduler = context.getSystemService(JobScheduler::class.java)
        assertEquals(emptyList<JobInfo>(), scheduler.allPendingJobs)
        repository.enqueueDownloads(listOf(dao.getTrackById("remote_a")!!))
        assertTrue(scheduler.allPendingJobs.single().isUserInitiated)
        assertFalse(repository.runTransfers { _, _ -> })
        assertTrue(dao.getTrackById("remote_a")!!.isKeptFromServer)

        // Out of reach: what is left is for the next run, which can be in a new process.
        server.answer = { if (it.endsWith("/file")) 503 to "{}" else null }
        repository.enqueueDownloads(listOf(dao.getTrackById("remote_b")!!))
        val progress = mutableListOf<TransferState>()
        assertTrue(repository.runTransfers { downloads, _ -> progress += downloads })
        assertTrue(progress.all { it.isActive && it.total == 1 })
        server.answer = { null }
        val restarted = MusicRepository(context, repository.db, server.clientBuilder)
        assertFalse(restarted.runTransfers { _, _ -> })
        assertTrue(dao.getTrackById("remote_b")!!.isKeptFromServer)
        assertFalse(restarted.hasUnfinishedDownloads())
    }

    private fun spotifyFile(): Uri =
        picked("YourLibrary.json", """{"tracks":[{"artist":"Artist","track":"a"},{"artist":"Artist","track":"iron"}]}""")

    @Test
    fun theServerTakesInWhatAnotherServiceKnew() = runBlocking {
        signIn()
        server.wanted += listOf("iron", "zinc")
        assertEquals(1, repository.importSpotify(listOf(spotifyFile())).getOrThrow().songs.matched)
        assertEquals("""{"songs":[["a","Artist",null],["iron","Artist",null]],"playlists":[],"favorites":[0,1],"plays":[]}""", server.imports.single())
        assertEquals(emptyList<Any>(), dao.getWantedTracks())
        val songs = repository.observeWantedSongs().first { it.isNotEmpty() }
        assertEquals(listOf("iron" to true, "zinc" to true), songs.map { it.id to it.isOnServer })

        repository.takeForWanted(songs[0], "a").getOrThrow()
        // The server has found it itself by now.
        repository.takeForWanted(songs[0], "a").getOrThrow()
        repository.removeWanted(songs[1], null).getOrThrow()
        assertEquals(emptyList<String>(), server.wanted.toList())

        server.answer = { if (it == "POST /import") 404 to "" else null }
        val error = repository.importSpotify(listOf(spotifyFile())).exceptionOrNull()
        assertEquals("The server is too old for this app", error?.message)
    }

    @Test
    fun withoutAServerThePhoneTakesItInAndAServerFillsItLater() = runBlocking {
        assertEquals(0 to 2, repository.importSpotify(listOf(spotifyFile())).getOrThrow().songs.let { it.matched to it.total })
        assertEquals(listOf("a", "iron"), repository.observeWantedSongs().first().map { it.title })
        // They are in no list and in no Stats.
        assertEquals(emptyList<Any>(), repository.favoriteTracks.first())
        signIn()
        assertEquals(listOf("a"), repository.favoriteTracks.first().map { it.id.removePrefix(REMOTE_ID_PREFIX) })
        assertEquals(listOf("iron"), dao.getWantedTracks().map { it.title })
        withTimeout(20_000L) { while ("a" !in server.favorites) delay(20) }
    }
}
