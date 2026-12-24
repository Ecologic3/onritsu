package app.onritsu.android.player

import android.content.ComponentName
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.service.media.MediaBrowserService
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaBrowser
import androidx.media3.session.MediaController
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaSession
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionToken
import coil.Coil
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Browses and starts music the way a car does. */
@OptIn(UnstableApi::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CarTest : PlayerHarness() {
    private val changed = mutableListOf<String>()
    private val refusals = mutableListOf<String>()
    private lateinit var browser: MediaBrowser

    @Before
    fun connect() {
        Coil.setImageLoader(app.newImageLoader())
        val token = SessionToken(app, ComponentName(app, OnritsuPlaybackService::class.java))
        val listener = object : MediaBrowser.Listener {
            override fun onChildrenChanged(browser: MediaBrowser, parentId: String, itemCount: Int, params: LibraryParams?) {
                changed += "$parentId $itemCount"
            }

            override fun onError(controller: MediaController, sessionError: SessionError) {
                refusals += sessionError.message
            }
        }
        browser = await(MediaBrowser.Builder(app, token).setListener(listener).buildAsync())
        val songs = listOf("a", "b", "c", "d").mapIndexed { i, id ->
            track(id, Uri.fromFile(wav(id, 30)).toString(), 30_000L).copy(
                title = listOf("Moss", "River", "Moss", "Loom")[i],
                artist = listOf("Pines", "Pines", "Vela feat. Pines", "Machines")[i],
                album = listOf("Growth", "Growth", null, "Loom")[i],
                trackNumber = i,
                relPath = listOf("one/a.wav", "one/two/b.wav", "c.wav", "one/d.wav")[i],
                createdAt = i.toLong(),
            )
        }
        runBlocking { app.repository.dao.insertTracks(songs) }
    }

    @After
    fun disconnect() = browser.release()

    private fun <T> await(future: ListenableFuture<T>): T {
        waitFor("answer") { future.isDone }
        return future.get()
    }

    private fun children(id: String, page: Int = 0, size: Int = 1_000): List<MediaItem> =
        await(browser.getChildren(id, page, size, null)).value!!

    private fun names(items: List<MediaItem>) = items.map { it.mediaMetadata.title.toString() }

    private fun open(vararg path: String): List<MediaItem> =
        path.fold(children(await(browser.getLibraryRoot(null)).value!!.mediaId)) { items, name ->
            children(items.first { it.mediaMetadata.title.toString() == name }.mediaId)
        }

    private fun toggleFavorite(id: String) = runBlocking { app.repository.toggleFavorite(app.repository.dao.getTrackById(id)!!) }

    private fun play(item: MediaItem) {
        var isLoaded = false
        val listener = object : Player.Listener {
            override fun onTimelineChanged(timeline: Timeline, reason: Int) {
                isLoaded = isLoaded || reason == Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED
            }
        }
        player!!.addListener(listener)
        browser.setMediaItem(item)
        browser.prepare()
        browser.play()
        waitFor("songs") { isLoaded }
        player!!.removeListener(listener)
        waitFor("playback") { player?.isPlaying == true && playback.state.value.isPlaying }
        assertSameOrder()
    }

    private fun ask(query: String, vararg extras: Pair<String, String>): String? {
        val request = MediaItem.RequestMetadata.Builder().setSearchQuery(query)
            .setExtras(Bundle().apply { extras.forEach { putString(it.first, it.second) } }).build()
        play(MediaItem.Builder().setRequestMetadata(request).build())
        return playback.state.value.currentTrack?.id
    }

    @Test
    fun theListsAreThoseOfTheMenu() {
        runBlocking { app.repository.createPlaylist("Road trip", listOf("d", "a").map { app.repository.dao.getTrackById(it)!! }) }
        assertEquals(listOf("Playlists", "Artists", "Albums", "Folders"), names(open()))
        assertEquals(
            listOf("All songs", "Favorites", "Road trip", "Recently added", "Most played", "Never played", "On this phone"),
            names(open("Playlists")),
        )
        assertEquals(listOf("Shuffle", "Loom", "Moss"), names(open("Playlists", "Road trip")))
        assertEquals(listOf("Shuffle", "Loom", "Moss", "River", "Moss"), names(open("Playlists", "Recently added")))
        assertEquals(emptyList<String>(), names(open("Playlists", "Favorites")))
        assertEquals(listOf("Machines", "Pines", "Vela"), names(open("Artists")))
        assertEquals(listOf("Shuffle", "Moss", "River", "Moss"), names(open("Artists", "Pines")))
        assertEquals(listOf("Growth", "Loom", "Singles"), names(open("Albums")))
        assertEquals(listOf("one", "Moss"), names(open("Folders")))
        assertEquals(listOf("two", "Shuffle", "Moss", "Loom"), names(open("Folders", "one")))
        assertEquals(listOf("River"), names(open("Folders", "one", "two")))
    }

    @Test
    fun everyItemCanBeAskedForAndLongListsComeInParts() {
        for (list in listOf(open(), open("Playlists"), open("Artists", "Pines"), open("Albums"), open("Folders", "one"))) {
            for (item in list) assertEquals(item, await(browser.getItem(item.mediaId)).value)
        }
        val all = open("Playlists").first().mediaId
        assertEquals(names(children(all)), (0..2).flatMap { names(children(all, page = it, size = 2)) })
        for (id in listOf("nonsense", "song\n", "shuffle\n", "playlist:", "letter\n", "letter\nX\n", "folder:/", "artist:", "search:")) {
            await(browser.subscribe(id, null))
            await(browser.getItem(id))
            val result = await(browser.getChildren(id, 0, 10, null))
            assertTrue(id, result.value.isNullOrEmpty() || id == "search:")
        }
        assertEquals(LibraryResult.RESULT_ERROR_BAD_VALUE, await(browser.getChildren("nonsense", 0, 10, null)).resultCode)
    }

    @Test
    fun manyArtistsAreSortedByLetter() {
        val names = (1..290).map { "Band $it" } + listOf("Élan", "Eel", "Čaj", "99 Cats", "!Noise", "漢字", "Zed", "zoo")
        runBlocking { app.repository.dao.insertTracks(names.map { track(it).copy(artist = it, album = it) }) }
        assertEquals(listOf("#", "B", "C", "E", "M", "P", "V", "Z", "漢"), names(open("Artists")))
        assertEquals(listOf("Eel", "Élan"), names(open("Artists", "E")))
        assertEquals(listOf("!Noise", "99 Cats"), names(open("Artists", "#")))
        assertEquals(290, open("Albums", "B").size)
        for (item in open("Artists") + open("Artists", "Z")) assertEquals(item, await(browser.getItem(item.mediaId)).value)
        assertEquals("Title Zed", names(open("Artists", "Z", "Zed")).single())
    }

    @Test
    fun aChosenSongPlaysItsListFromThere() {
        play(open("Artists", "Pines").first { it.mediaMetadata.title.toString() == "River" })
        val state = playback.state.value
        assertEquals(listOf("a", "b", "c"), state.queue.map { it.id })
        assertEquals("b", state.currentTrack?.id)
        assertEquals(PlaySource("artist:Pines", "Pines"), state.source)
        assertFalse(state.shuffle)

        play(open("Folders", "one").first { it.mediaMetadata.title.toString() == "Shuffle" })
        assertTrue(playback.state.value.shuffle)
        assertEquals(setOf("a", "d"), playback.state.value.queue.map { it.id }.toSet())
        assertEquals(emptyList<String>(), errors)
    }

    @Test
    fun spokenRequestsFindSongsArtistsAlbumsAndPlaylists() {
        runBlocking { app.repository.createPlaylist("Road trip", app.repository.dao.getTracksByIds(listOf("d"))) }
        assertEquals("d", ask("road trip"))
        assertEquals("Road trip", playback.state.value.source?.name)
        assertEquals("b", ask("river"))
        // The song starts the whole library, so the music goes on after it.
        assertEquals(4, playback.state.value.queue.size)
        ask("pines")
        assertEquals("artist:Pines", playback.state.value.source?.key)
        assertEquals("c", ask("moss by vela", MediaStore.EXTRA_MEDIA_TITLE to "Moss", MediaStore.EXTRA_MEDIA_ARTIST to "Vela"))
        ask("growth by pines", MediaStore.EXTRA_MEDIA_ALBUM to "Growth", MediaStore.EXTRA_MEDIA_ARTIST to "Pines")
        assertEquals(listOf("a", "b"), playback.state.value.queue.map { it.id })
        ask("moss pines")
        assertEquals(setOf("a", "c"), playback.state.value.queue.map { it.id }.toSet())
    }

    @Test
    fun anythingGoesOnWithTheQueueOrShufflesEverything() {
        ask("")
        assertEquals(4, playback.state.value.queue.size)
        assertTrue(playback.state.value.shuffle)

        ask("road", MediaStore.EXTRA_MEDIA_ALBUM to "Growth")
        val before = playback.state.value.queue.map { it.id }
        playback.seekTo(9_000L)
        playback.togglePlayPause()
        waitFor("pause") { player?.isPlaying == false }
        ask("")
        assertEquals(before, playback.state.value.queue.map { it.id })
        assertTrue(player!!.currentPosition >= 9_000L)
    }

    @Test
    fun nothingToPlayLeavesThePlayerAlone() {
        play(open("Artists", "Machines").single())
        val request = MediaItem.RequestMetadata.Builder().setSearchQuery("polka").build()
        browser.setMediaItem(MediaItem.Builder().setRequestMetadata(request).build())
        waitFor("the reason") { refusals.isNotEmpty() }
        assertEquals(listOf("No matches"), refusals)
        assertEquals(listOf("d"), playback.state.value.queue.map { it.id })
        assertTrue(player!!.isPlaying)
    }

    @Test
    fun searchFindsArtistsAlbumsAndSongs() {
        await(browser.search("loom", null))
        val found = await(browser.getSearchResult("loom", 0, 100, null)).value!!
        assertEquals(listOf("Loom", "Loom"), names(found))
        assertEquals(listOf(true, false), found.map { it.mediaMetadata.isBrowsable })
        play(found.last())
        assertEquals("d", playback.state.value.currentTrack?.id)
        assertEquals(emptyList<MediaItem>(), await(browser.getSearchResult(" ", 0, 100, null)).value)
    }

    @Test
    fun aChangedListIsAnnounced() {
        val favorites = open("Playlists")[1].mediaId
        assertEquals(emptyList<String>(), names(children(favorites)))
        await(browser.subscribe(favorites, null))
        toggleFavorite("b")
        waitFor("news") { changed.isNotEmpty() }
        assertEquals(listOf("River"), names(children(favorites)))
        advance(500L)
        assertEquals(listOf("$favorites 1"), changed)
    }

    @Test
    fun aChangeRightBeforeAListIsFollowedIsAnnounced() {
        val favorites = open("Playlists")[1].mediaId
        assertEquals(emptyList<String>(), names(children(favorites)))
        toggleFavorite("b")
        await(browser.subscribe(favorites, null))
        waitFor("news") { changed.isNotEmpty() }
        assertEquals(listOf("River"), names(children(favorites)))
        advance(500L)
        assertEquals(listOf("$favorites 1"), changed)
    }

    @Test
    fun onlyCarsAndTrustedAppsSeeTheLibrary() {
        val session = service.get().sessions.single()
        val recent = Bundle().apply { putBoolean(MediaBrowserService.BrowserRoot.EXTRA_RECENT, true) }
        fun canBrowse(name: String, isTrusted: Boolean, hints: Bundle = Bundle.EMPTY): Boolean {
            val app = MediaSession.ControllerInfo.createTestOnlyControllerInfo(name, 1, 10_500, 0, 0, isTrusted, hints, true)
            return service.get().sessionCallback.onConnect(session, app).availableSessionCommands
                .contains(SessionCommand.COMMAND_CODE_LIBRARY_GET_LIBRARY_ROOT)
        }
        assertTrue(canBrowse("com.google.android.projection.gearhead", isTrusted = false))
        assertTrue(canBrowse("com.example.watch", isTrusted = true))
        assertFalse(canBrowse("com.example.other", isTrusted = false))
        // Otherwise the player would come back after it was closed.
        assertFalse(canBrowse("com.android.systemui", isTrusted = true, recent))
        val notification = session.mediaNotificationControllerInfo
        assertTrue(
            notification == null || !service.get().sessionCallback.onConnect(session, notification).availableSessionCommands
                .contains(SessionCommand.COMMAND_CODE_LIBRARY_GET_LIBRARY_ROOT),
        )
    }

    @Test
    fun coversComeFromTheAppAndNotFromAFile() {
        val file = File(app.cacheDir, "cover.png")
        file.outputStream().use { Bitmap.createBitmap(500, 500, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }.compress(Bitmap.CompressFormat.PNG, 100, it) }
        runBlocking { app.repository.dao.setCoverPath("d", file.path) }
        val uri = open("Artists").first { it.mediaMetadata.title.toString() == "Machines" }.mediaMetadata.artworkUri!!
        assertEquals("${app.packageName}.covers", uri.authority)
        // Pipes are files here, which can be read before anything was written.
        val input = ParcelFileDescriptor.AutoCloseInputStream(app.contentResolver.openFileDescriptor(uri, "r"))
        var bytes = ByteArray(0)
        waitFor("cover") {
            bytes += input.readBytes()
            bytes.isNotEmpty() && BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.width == 320
        }
        input.close()
        assertNull(open("Artists").first { it.mediaMetadata.title.toString() == "Pines" }.mediaMetadata.artworkUri)
    }
}
