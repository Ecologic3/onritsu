package app.onritsu.android.ui

import android.net.Uri
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.annotation.Config
import java.io.File
import java.util.Collections

@Config(sdk = [34], qualifiers = "w390dp-h760dp-xhdpi")
class SongFinderTest : UiHarness() {
    private val server = MockWebServer()
    private val asked = Collections.synchronizedList(mutableListOf<String>())

    @Volatile private var importers = """[{"id":"off","name":"Off","base_url":"http://off","enabled":false},{"id":"side","name":"Side","base_url":"http://side"}]"""
    @Volatile private var jobs = "[]"
    @Volatile private var songs = listOf("Harbor")
    @Volatile private var refused = emptySet<String>()
    @Volatile private var canWrite = true
    @Volatile private var readsLibrary = false
    @Volatile private var wanted = emptyList<String>()

    @Before
    fun startServer() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!.removePrefix("/api/v1")
                val what = path.substringBefore('?')
                if (what in refused) return MockResponse().setResponseCode(502).setBody("""{"error":"importer_search_failed"}""")
                val body = when (what) {
                    "/health" -> """{"status":"ok","name":"onritsu","version":"1","api_version":1,"min_app_api_version":1,"setup_required":false}"""
                    "/auth/me" -> """{"user":{"id":"u","username":"user","role":"admin"}}"""
                    "/libraries" -> """{"libraries":[{"id":"lib","name":"Music","root_path":"/m","available":true,"can_write":$canWrite,"track_count":1}]}"""
                    "/tracks" -> """{"tracks":[${songs.joinToString { """{"id":"${it.lowercase()}","library_id":"lib","rel_path":"$it.wav","format":"wav","duration_ms":3000,"title":"$it","artist":"Vela"}""" }}]}"""
                    "/playlists" -> """{"playlists":[{"id":"mix","name":"Metal","track_count":0}]}"""
                    "/playlists/mix" -> """{"playlist":{"id":"mix","name":"Metal","track_count":0},"tracks":[]}"""
                    "/wanted-songs" -> """{"songs":[${wanted.joinToString { """{"id":"$it","title":"$it","artist":"Vela","album":"Old","plays":3}""" }}]}"""
                    "/wanted-songs/Iron/track" -> {
                        asked += request.body.readUtf8()
                        wanted = emptyList()
                        "{}"
                    }
                    "/importers" -> """{"importers":$importers}"""
                    "/importers/side/search" -> {
                        asked += path
                        """{"items":[{"id":"a&1","title":"Glass","artist":"Vela","album":"Tide","duration_ms":61000},{"id":"b","title":"Copper"},{"id":"b","title":"Copper"}]}"""
                    }
                    "/importers/side/import" -> {
                        asked += request.body.readUtf8()
                        """{"job_id":"j${asked.count { it.startsWith("{") }}"}"""
                    }
                    "/importers/side/capabilities" -> """{"supports_library":$readsLibrary}"""
                    "/importers/side/library" -> {
                        asked += "${request.getHeader("Content-Length")} ${request.body.readUtf8()}"
                        """{"playlists":1,"songs":{"matched":1,"total":2},"plays":{"matched":0,"total":0}}"""
                    }
                    "/importers/side/jobs" -> """{"jobs":$jobs}"""
                    else -> return MockResponse().setResponseCode(404).setBody("""{"error":"not_found"}""")
                }
                return MockResponse().setBody(body)
            }
        }
        server.start()
        app.repository.prefs.serverUrl = server.url("/").toString().removeSuffix("/")
        app.repository.prefs.bearerToken = "token"
        app.repository.prefs.userRole = "owner"
    }

    @After
    fun stopServer() = server.shutdown()

    private fun openAddMusic() {
        tap("Menu")
        tap("Add music")
        await("Song or link")
    }

    private fun search(text: String) {
        type("Song or link", text)
        tap("Search")
    }

    @Test
    fun aSongIsAddedWhileTheMusicGoesOnAndPlaysWithTheNextTap() {
        launch()
        openAddMusic()
        await("Importers")
        search("glass")
        await("Glass")
        assertEquals(listOf("/importers/side/search?q=glass"), asked.toList())
        assertEquals(1, all("Add Copper").size)
        assertTrue(all("Glass").first().spoken, has("Glass Vela - Tide 1:01"))
        assertFalse(has("Upload"))
        assertFalse(has("Importers"))

        jobs = """[{"id":"j1","status":"running"}]"""
        tap("Glass")
        await("Adding")
        tap("Glass")
        assertEquals(listOf("""{"id":"a&1","library_id":"lib"}"""), asked.drop(1))
        songs = listOf("Harbor", "Glass")
        jobs = """[{"id":"j1","status":"done","track_id":"glass"}]"""
        await("Added")
        await("Glass added")
        assertNull(playback.state.value.currentTrack)
        assertTrue(has("Add Copper"))

        tap("Glass")
        waitFor("the song") { playback.state.value.currentTrack?.remoteId == "glass" }

        tap("Clear")
        await("Upload")
        assertEquals("", find { it.config.contains(SemanticsActions.SetText) }.config.getOrNull(SemanticsProperties.EditableText)?.text)
        search("glass")
        await("Added")
    }

    @Test
    fun aFilterWithoutAMatchLeadsToTheSearch() {
        launch()
        await("Harbor")
        tap("Filter")
        type("Filter", "glass")
        await("No matches")
        await("Add music")
        assertEquals(emptyList<String>(), asked.toList())
        tap("Add music")
        await("Add Glass")
        assertEquals("glass", find { it.config.contains(SemanticsActions.SetText) }.config.getOrNull(SemanticsProperties.EditableText)?.text)
        assertEquals(listOf("/importers/side/search?q=glass"), asked.toList())
    }

    @Test
    fun withoutAnImporterOrAPlaceForSongsNothingIsOffered() {
        importers = "[]"
        launch()
        await("Harbor")
        tap("Filter")
        type("Filter", "glass")
        await("No matches")
        settle(1_500)
        assertFalse(has("Add music"))
        tap("Clear")
        tap("Menu")
        tap("Add music")
        await("Add importer")
        assertFalse(has("Song or link"))

        importers = """[{"id":"side","name":"Side","base_url":"http://side"}]"""
        canWrite = false
        model.finder.load()
        await("Remove Side")
        assertFalse(has("Song or link"))
        assertFalse(has("Upload"))
    }

    @Test
    fun aFailureSaysWhyAndCanBeTriedAgain() {
        launch()
        openAddMusic()
        search("glass")
        jobs = """[{"id":"j1","status":"error","error":"not available"}]"""
        tap("Add Glass")
        await("Glass Not added: Not available")
        assertFalse(has("Glass not added"))
        // The importer was restarted and forgot its jobs.
        jobs = """[{"id":"j2","status":"running"}]"""
        tap("Retry Glass")
        await("Adding")
        openPageAndWaitFor("[]", "Glass not added: Importer stopped")

        tap("Menu")
        tap("Add music")
        await("Retry Glass")
        refused = setOf("/importers/side/search")
        tap("Search")
        await("Importer unreachable")
        refused = emptySet()
        tap("Retry")
        await("Add Copper")
    }

    private fun openPageAndWaitFor(answer: String, message: String) {
        tap("Menu")
        tap("Stats")
        jobs = answer
        await(message)
    }

    @Test
    fun aSongIsAddedWhileAnotherPageIsOpenAndALinkGetsItsTitle() {
        launch()
        openAddMusic()
        type("Song or link", "https://example.com/a")
        assertFalse(has("Search"))
        jobs = """[{"id":"j1","status":"queued"}]"""
        find { it.config.getOrNull(SemanticsProperties.Text)?.singleOrNull()?.text == "Add" }.let { touch(windows.last(), it.boundsInWindow.center) }
        await("Adding")
        assertEquals(listOf("""{"url":"https://example.com/a","library_id":"lib"}"""), asked.toList())
        songs = listOf("Harbor", "Glass")
        tap("Menu")
        tap("All songs")
        assertFalse(has("Glass Vela 0:03"))
        jobs = """[{"id":"j1","status":"done","title":"Glass","track_id":"glass"}]"""
        await("Glass added")
        await("Glass Vela 0:03")
        tap("Menu")
        tap("Add music")
        await("Glass")
        assertFalse(has("https://example.com/a Not added"))
    }

    @Test
    fun signingOutForgetsTheSearch() {
        launch()
        openAddMusic()
        search("glass")
        await("Add Glass")
        model.signOut(keepDownloads = false)
        waitFor("the end") { settle(100); !model.serverConnected }
        assertNull(model.finder.songs)
        assertFalse(has("Song or link"))
        assertTrue(has("Scan phone"))
    }

    @Test
    fun aMissingSongOfAPlaylistIsSearchedWithATap() {
        wanted = listOf("Iron")
        launch()
        tap("Menu")
        tap("Metal")
        await("Missing")
        await("Iron")
        assertTrue(texts().toString(), has("Iron Vela - Old 3 plays"))
        assertFalse(has("No songs"))
        waitFor("the importer") { settle(100); model.finder.isReady }
        tap("Iron")
        await("Missing song Vela - Iron")
        await("Add Copper")
        assertEquals("/importers/side/search?q=Vela+Iron", asked.single())

        jobs = """[{"id":"j1","status":"done","track_id":"copper"}]"""
        tap("Copper")
        await("Copper added")
        assertEquals("""{"track_id":"copper"}""", asked.last())
        assertFalse(has("Missing song"))
        assertFalse(has("Copper still missing"))
    }

    @Test
    fun allMissingSongsAreOnTheirOwnPage() {
        wanted = listOf("Iron", "Zinc")
        launch()
        openAddMusic()
        await("Missing 2 songs")
        tap("Missing")
        await("Iron")
        tap("Filter")
        type("Filter", "zinc")
        await("1 song")
        assertFalse(has("Iron"))
        back()
        await("Import data")
    }

    @Test
    fun anImporterReadsTheExportOfItsService() {
        launch()
        openAddMusic()
        await("Spotify")
        settle()
        assertEquals(1, all("Import data").size)

        readsLibrary = true
        model.finder.load()
        waitFor("the reader") { settle(100); model.finder.readers.isNotEmpty() }
        scrollToTheEnd()
        assertEquals(2, all("Import data").size)
        val file = File(app.cacheDir, "export.zip").apply { writeText("zip") }
        model.importExport("side", Uri.fromFile(file))
        await("Imported 1 playlist, 1 song missing")
        assertEquals("3 zip", asked.last())
        assertNull(model.importing)
    }
}
