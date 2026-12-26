package app.onritsu.android.data

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString.Companion.encodeUtf8
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class AppUpdatesTest {
    private val context = RuntimeEnvironment.getApplication()
    private val prefs = Prefs(context)
    private val server = MockWebServer()
    private var version = "1.1.0"
    private var sum = "app".encodeUtf8().sha256().hex()
    private var downloads = 0

    @Before
    fun startServer() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = MockResponse().setBody(
                when (request.path) {
                    "/latest" -> release()
                    "/newest" -> "[${release()}]"
                    "/none" -> "[]"
                    "/sums" -> "${"0".repeat(64)}  other.tar.gz\n$sum  onritsu-$version.apk\n"
                    else -> "app".also { downloads++ }
                },
            )
        }
        server.start()
    }

    private fun release() = """{"tag_name":"v$version","draft":false,"assets":[
        {"name":"SHA256SUMS","browser_download_url":"${server.url("/sums")}"},
        {"name":"onritsu-$version.apk","browser_download_url":"${server.url("/apk")}"}]}"""

    @After
    fun stopServer() = server.shutdown()

    private fun updates(running: String = "1.0.0", from: String = "/latest") =
        AppUpdates(context, OkHttpClient(), prefs, server.url(from).toString(), running)

    private fun files() = context.cacheDir.list()!!.filter { it.startsWith("update-") }

    @Test
    fun aNewerVersionIsDownloadedOnce() = runBlocking {
        val updates = updates()
        assertEquals("1.1.0", updates.look(download = false))
        assertEquals("1.1.0", updates.available.value)
        assertEquals(emptyList<String>(), files())
        assertFalse(updates.needsUser("1.1.0"))
        repeat(2) { updates.look(download = true) }
        assertEquals(listOf("update-1.1.0.apk"), files())
        assertEquals("app", File(context.cacheDir, files().single()).readText())
        assertEquals(1, downloads)

        version = "1.2.0"
        updates.look(download = true)
        assertEquals(listOf("update-1.2.0.apk"), files())
        // It is installed by now.
        assertNull(updates("1.2.0").look(download = true))
        assertEquals(emptyList<String>(), files())
    }

    @Test
    fun testVersionsLookAtTheNewestOne() = runBlocking {
        version = "1.1.0-beta.2"
        assertEquals("1.1.0-beta.2", updates("1.1.0-beta.1", "/newest").look(download = true))
        assertEquals(listOf("update-1.1.0-beta.2.apk"), files())
        assertNull(updates("1.1.0-beta.2", "/newest").look(download = true))
        assertNull(updates("1.1.0-beta.1", "/none").look(download = true))
    }

    @Test
    fun aDamagedDownloadIsNotKept() {
        sum = "1".repeat(64)
        assertThrows(IOException::class.java) { runBlocking { updates().look(download = true) } }
        assertEquals(emptyList<String>(), files())
    }

    @Test
    fun theUserIsAskedUntilTheAppMayInstall() = runBlocking {
        val updates = updates()
        updates.look(download = true)
        shadowOf(context.packageManager).setCanRequestPackageInstalls(false)
        assertTrue(updates.needsUser("1.1.0"))
        shadowOf(context.packageManager).setCanRequestPackageInstalls(true)
        assertFalse(updates.needsUser("1.1.0"))
        prefs.updateToConfirm = "1.1.0"
        assertTrue(updates.needsUser("1.1.0"))
    }

    @Test
    fun laterIsAnAnswerForThreeDays() = runBlocking {
        val updates = updates()
        updates.look(download = true)
        prefs.updateToConfirm = "1.1.0"
        assertTrue(updates.mayAsk("1.1.0"))
        prefs.offeredUpdate = "1.1.0"
        assertFalse(updates.mayAsk("1.1.0"))
        assertFalse(updates.mayAsk("1.1.0", prefs.offeredUpdateAt + AppUpdates.ASK_AGAIN_MS - 1L))
        assertTrue(updates.mayAsk("1.1.0", prefs.offeredUpdateAt + AppUpdates.ASK_AGAIN_MS))
        prefs.offeredUpdate = "1.0.9"
        assertTrue(updates.mayAsk("1.1.0"))
    }

    @Test
    fun versionsAreInTheOrderOfTheReleases() {
        val sorted = listOf("0.9.9", "1.0.0-alpha.2", "1.0.0-beta.1", "1.0.0-rc.1", "1.0.0-rc.12", "1.0.0", "1.0.1", "1.2.0", "1.10.0")
        for ((old, new) in sorted.zipWithNext()) {
            assertTrue("$new > $old", AppUpdates.isNewer(new, old))
            assertFalse("$old > $new", AppUpdates.isNewer(old, new))
        }
        for (odd in listOf("", "1", "1.2", "1.2.3.4", "1.2.x", "1.2.3-dev", "../1.2.3", "1.2.3")) assertFalse(odd, AppUpdates.isNewer(odd, "1.2.3"))
    }
}
