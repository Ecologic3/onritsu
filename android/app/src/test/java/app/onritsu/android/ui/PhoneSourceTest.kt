package app.onritsu.android.ui

import android.content.Context
import android.net.Uri
import app.onritsu.android.data.FakeMediaStore
import app.onritsu.android.data.MusicRepository
import app.onritsu.android.data.PhoneSource
import app.onritsu.android.data.local.SongStore
import app.onritsu.source.SongSource
import app.onritsu.source.SourceException
import app.onritsu.source.SourceFile
import app.onritsu.source.SourceSong
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch

/** A build that finds songs on the phone itself. */
@Config(sdk = [34], qualifiers = "w390dp-h760dp-xhdpi")
class PhoneSourceTest : UiHarness() {
    private val found = SourceSong("1", "Glass", "Vela", "Tide", 61_000L)

    @Volatile private var problem: String? = null
    @Volatile private var hold = CountDownLatch(0)
    @Volatile private var asked: Pair<SourceSong?, String?>? = null

    private val source = object : SongSource {
        override val libraryName = "Tapes"

        override fun readLibrary(context: Context, export: File): String {
            problem?.let { throw SourceException(it) }
            return """{"songs":[["${export.readText()}","Vela",null]],"playlists":[{"name":"Metal","songs":[0]}],"favorites":[],"plays":[[0,1700000000,60000,0]]}"""
        }

        override fun search(context: Context, query: String): List<SourceSong> {
            problem?.let { throw SourceException(it) }
            return listOf(found, SourceSong("2", "Copper"))
        }

        override fun fetch(context: Context, song: SourceSong?, link: String?, folder: File): SourceFile {
            asked = song to link
            hold.await()
            problem?.let { throw SourceException(it) }
            val file = wav("fetched", 3).copyTo(File(folder, "song.wav"))
            return SourceFile(file, song?.title ?: "Linked", song?.artist, song?.album)
        }
    }

    @Before
    fun bringSource() {
        FakeMediaStore.install()
        val store = SongStore(app, File(app.filesDir, "imported_audio")) { _, _, _ -> }
        val phone = PhoneSource(app, scope, source, store, app.repository::addStored)
        MusicRepository::class.java.getDeclaredField("phoneSource").apply { isAccessible = true }.set(app.repository, phone)
    }

    private fun search(text: String) {
        type("Song or link", text)
        tap("Search")
    }

    @Test
    fun aSongIsAddedAndPlaysWithoutAServer() {
        launch()
        tap("Add music")
        await("Song or link")
        assertFalse(texts().toString(), has("Upload") || has("Library") || has("Importer") || has("Add importer"))

        hold = CountDownLatch(1)
        search("glass")
        await("Glass")
        assertTrue(all("Glass").first().spoken, has("Glass Vela - Tide 1:01"))
        tap("Glass")
        await("Adding")
        tap("Glass")
        hold.countDown()
        await("Glass added")
        assertEquals(found to null, asked)
        assertEquals(1, app.repository.phoneSource!!.jobs.size)
        assertEquals(emptyList<String>(), app.cacheDir.list()!!.filter { it.startsWith("fetch_") })
        assertNull(playback.state.value.currentTrack)

        tap("Glass")
        waitFor("the song") { playback.state.value.currentTrack?.title == "Glass" }
        tap("Menu")
        tap("All songs")
        await("Glass")
    }

    @Test
    fun aLinkIsAddedAndProblemsAreShown() {
        launch()
        tap("Add music")
        await("Song or link")
        problem = "No connection"
        search("glass")
        await("No connection")
        problem = "This link is a list, not a song"
        type("Song or link", "https://example.org/a")
        val add = nodes().first { it.text == "Add" }
        touch(add.window, add.node.boundsInWindow.center)
        await("Not added: This link is a list, not a song")
        problem = null
        tap("Retry https://example.org/a")
        await("Linked added")
        assertEquals(null to "https://example.org/a", asked)
    }

    @Test
    fun theExportOfItsServiceIsReadOnThePhone() {
        val export = File(app.cacheDir, "tapes.zip").apply { writeText("Iron") }
        launch()
        tap("Add music")
        await("Tapes")
        assertEquals(2, all("Import data").size)
        problem = "No Tapes data"
        model.importExport(PHONE, Uri.fromFile(export))
        await("Import failed: No Tapes data")
        problem = null
        model.importExport(PHONE, Uri.fromFile(export))
        await("Imported 1 playlist, 1 play, 1 song missing")
        await("Missing 1 song")
        assertEquals(emptyList<String>(), app.cacheDir.list()!!.filter { it.startsWith("export_") })
        tap("Menu")
        tap("Metal")
        await("Iron")
    }

    @Test
    fun anImporterOfTheServerComesFirst() {
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody(
                when (request.path!!.removePrefix("/api/v1").substringBefore('?')) {
                    "/health" -> """{"status":"ok","name":"onritsu","version":"1","api_version":1,"min_app_api_version":1,"setup_required":false}"""
                    "/auth/me" -> """{"user":{"id":"u","username":"user","role":"admin"}}"""
                    "/libraries" -> """{"libraries":[{"id":"lib","name":"Music","root_path":"/m","available":true,"can_write":true,"track_count":1}]}"""
                    "/tracks" -> """{"tracks":[]}"""
                    "/playlists" -> """{"playlists":[]}"""
                    "/importers" -> """{"importers":[{"id":"side","name":"Side","base_url":"http://side"}]}"""
                    "/importers/side/search" -> """{"items":[{"id":"a","title":"Server song"}]}"""
                    "/importers/side/jobs" -> """{"jobs":[]}"""
                    else -> return MockResponse().setResponseCode(404).setBody("""{"error":"not_found"}""")
                },
            )
        }
        server.start()
        app.repository.prefs.serverUrl = server.url("/").toString().removeSuffix("/")
        app.repository.prefs.bearerToken = "token"
        launch()
        tap("Menu")
        tap("Add music")
        await("Importer Side")
        search("song")
        await("Server song")
        tap("Importer Side")
        tap("This phone")
        assertFalse(has("Server song"))
        search("song")
        await("Glass")

        // Stays chosen.
        model.finder.load()
        settle()
        assertTrue(has("Importer This phone"))

        tap("Menu")
        tap("Settings")
        tap("Upload new songs to the server")
        assertFalse(app.repository.prefs.uploadNewSongs)
        server.shutdown()
    }
}
