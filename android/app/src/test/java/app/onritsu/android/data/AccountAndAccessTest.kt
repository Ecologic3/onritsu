package app.onritsu.android.data

import android.content.Intent
import android.net.Uri
import app.onritsu.android.data.local.LocalScanner
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** What must not pass from one account to the next, and what has to outlive a closed app. */
class AccountAndAccessTest : AndroidDataTest() {
    private val server = FakeServer()
    private val db by lazy { inMemoryDatabase() }
    private var announced: String? = null
    private val repository by lazy { MusicRepository(context, db, server.clientBuilder, findServer = { announced }) }
    private val dao get() = db.dao()
    private val wanted get() = repository.wantedDownloads

    @Before
    fun addTracks() {
        for (id in listOf("a", "b", "c")) server.tracks[id] = FakeServer.Track(id)
    }

    @After
    fun closeDatabase() = db.close()

    private suspend fun signIn(user: String) =
        assertEquals(user, repository.loginServer("http://server", user, "pw").getOrThrow())

    private suspend fun playAndLikeWithoutConnection() {
        server.reachable = false
        val track = dao.getTrackById("remote_a")!!
        repository.recordPlay(track, 1_700_000_000L, 60_000L, 180_000L, completed = false, skipped = false)
        repository.toggleFavorite(track).getOrThrow()
        repository.disconnectServer(keepDownloads = true)
        server.reachable = true
        server.requests.clear()
    }

    private suspend fun signInWithADownload(user: String) {
        signIn(user)
        repository.enqueueDownloads(listOf(dao.getTrackById("remote_a")!!))
        withTimeout(20_000L) { repository.offlineTracks.first { it.isNotEmpty() } }
    }

    @Test
    fun aServerInTheOwnNetworkIsFollowedToItsNewAddress() = runBlocking {
        server.host = "192.168.1.5"
        repository.loginServer("http://192.168.1.5:6674", "me", "pw").getOrThrow()
        repository.enqueueDownloads(listOf(dao.getTrackById("remote_a")!!))
        withTimeout(20_000L) { repository.offlineTracks.first { it.isNotEmpty() } }
        repository.setKeepAll(true)

        server.host = "192.168.1.8"
        assertTrue(repository.syncFromServer().isFailure)
        for (wrong in listOf("https://192.168.1.8", "http://music.example.com", "http://192.168.1.9:6674")) {
            announced = wrong
            assertTrue(wrong, repository.syncFromServer().isFailure)
            assertEquals("http://192.168.1.5:6674", repository.prefs.serverUrl)
        }
        announced = "http://192.168.1.8:6674"
        server.serverId = "server-2"
        assertTrue("another server", repository.syncFromServer().isFailure)

        server.serverId = "server-1"
        assertEquals(3, repository.syncFromServer().getOrThrow())
        assertEquals(announced, repository.prefs.serverUrl)

        // Signing in at yet another address of it is the same account.
        repository.disconnectServer(keepDownloads = true)
        server.host = "music.example.com"
        repository.loginServer("https://music.example.com", "me", "pw").getOrThrow()
        assertTrue(dao.getTrackById("remote_a")!!.isKeptFromServer)
    }

    @Test
    fun aServerOnTheInternetIsNeverFollowed() = runBlocking {
        for (address in listOf("https://192.168.1.5", "http://music.example.com")) {
            server.host = null
            repository.loginServer(address, "me", "pw").getOrThrow()
            server.host = "192.168.1.8"
            announced = "http://192.168.1.8:6674"
            assertTrue(repository.syncFromServer().isFailure)
            assertEquals(address, repository.prefs.serverUrl)
        }
    }

    @Test
    fun unsentPlaysAndFavoritesDoNotReachAnotherAccount() = runBlocking {
        signInWithADownload("me")
        playAndLikeWithoutConnection()
        signIn("other")
        assertEquals(0, server.requests.count { it == "POST /plays" || it.startsWith("POST /favorites") })
        assertEquals(emptyList<String>(), server.favorites)
        assertFalse(dao.getTrackById("remote_a")!!.isFavorite)
    }

    @Test
    fun theSameAccountStillSendsThem() = runBlocking {
        signInWithADownload("me")
        playAndLikeWithoutConnection()
        signIn("me")
        assertTrue("POST /plays" in server.requests)
        assertEquals(listOf("a"), server.favorites)
    }

    private suspend fun allSaved(count: Int) =
        withTimeout(20_000L) { repository.offlineTracks.first { it.size == count } }

    @Test
    fun aSyncGoesOnWithDownloadsOfAnEarlierStart() = runBlocking {
        signIn("me")
        wanted.add(listOf("remote_a", "remote_c", "remote_gone"))
        assertTrue(repository.syncFromServer().isSuccess)
        assertEquals(setOf("remote_a", "remote_c"), allSaved(2).map { it.id }.toSet())
        withTimeout(20_000L) { while (wanted.all().isNotEmpty()) kotlinx.coroutines.delay(5L) }
    }

    @Test
    fun cancelledAndRemovedDownloadsAreNotWantedAnyMore() = runBlocking {
        signIn("me")
        wanted.add(listOf("remote_a", "remote_b"))
        repository.removeOfflineCopy(dao.getTrackById("remote_a")!!)
        assertEquals(setOf("remote_b"), wanted.all())
        repository.cancelDownloads()
        assertEquals(emptySet<String>(), wanted.all())
    }

    private fun file(id: Int): Uri = Uri.parse("content://docs/document/$id")

    private fun held() = context.contentResolver.persistedUriPermissions.map { it.uri.toString() }

    @Test
    fun manyPickedFilesLeaveTheMusicFolderReadable() {
        val folder = "content://docs/tree/music"
        context.contentResolver.takePersistableUriPermission(Uri.parse(folder), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.holdReadAccess(List(300) { file(it) })
        assertEquals(100, held().size)
        assertTrue(folder in held())
        assertTrue(file(299).toString() in held())

        context.releaseReadAccessExcept(setOf(folder))
        assertEquals(listOf(folder), held())
    }

    @Test
    fun foldersWithoutAccessAreNamed() = runBlocking {
        val kept = "content://docs/tree/kept"
        val lost = "content://docs/tree/lost"
        context.contentResolver.takePersistableUriPermission(Uri.parse(kept), Intent.FLAG_GRANT_READ_URI_PERMISSION)
        assertEquals(setOf(lost), LocalScanner(context).withoutAccess(setOf(kept, lost)))

        repository.prefs.localFolderUris = setOf(kept, lost)
        repository.scanLocalLibrary()
        assertEquals(setOf(lost), repository.foldersWithoutAccess.value)
        repository.removeLocalFolder(lost).getOrThrow()
        assertEquals(emptySet<String>(), repository.foldersWithoutAccess.value)
    }
}
