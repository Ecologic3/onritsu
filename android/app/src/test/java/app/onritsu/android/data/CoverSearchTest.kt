package app.onritsu.android.data

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoverSearchTest : AndroidDataTest() {
    private val asked = mutableListOf<String>()
    private val queries = mutableListOf<String>()
    private var failures = 0
    private var groups = "{}"
    private var recordings = "{}"

    /** Release groups with a front cover. */
    private var covers = setOf<String>()

    private fun answer(request: Request): Response.Builder {
        val url = request.url
        asked += "${url.host}${url.encodedPath}"
        val answer = Response.Builder().body("".toResponseBody("image/jpeg".toMediaType())).header("Content-Type", "image/jpeg")
        if (failures > 0) return answer.code(503).also { failures-- }
        return when (url.host) {
            "musicbrainz.org" -> {
                queries += url.queryParameter("query")!!
                answer.code(200).body((if (url.pathSegments.last() == "recording") recordings else groups).toResponseBody())
            }
            "coverartarchive.org" -> {
                val group = url.pathSegments[1]
                if (group in covers) answer.code(307).header("Location", "http://archive.org/$group.jpg") else answer.code(404)
            }
            else -> answer.code(200)
        }
    }

    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        answer(chain.request()).request(chain.request()).protocol(Protocol.HTTP_1_1).message("").build()
    }.build()
    private val db = inMemoryDatabase()
    private val search = CoverSearch(http, db.dao(), settleMs = 0L, pauseMs = 0L, retryMs = listOf(0L, 0L))
    private val track = localTrack("1", title = "Song", artist = "Kenshi Yonezu", album = "Discovery (Deluxe Edition)", durationMs = 200_000L)

    private fun credit(name: String, sortName: String = name) =
        """"artist-credit":[{"name":"$name","artist":{"name":"$name","sort-name":"$sortName"}}]"""

    private fun release(group: String, date: String, status: String = "Official", kinds: String = "") =
        """{"title":"$group","date":"$date","status":"$status","release-group":{"id":"$group","title":"$group","secondary-types":[$kinds]}}"""

    @Test
    fun findsTheAlbumUnderOtherSpellings() = runBlocking {
        covers = setOf("right", "remix", "other")
        groups = """{"release-groups":[
            {"id":"other","title":"Discovery",${credit("Somebody")}},
            {"id":"remix","title":"Discovery Remixed",${credit("Kenshi Yonezu")}},
            {"id":"right","title":"DISCOVERY",${credit("米津玄師", "Yonezu, Kenshi")}}]}"""
        assertEquals("https://archive.org/right.jpg", search.find(track))
        assertEquals(listOf("releasegroup:\"Discovery\" AND (artist:\"Kenshi Yonezu\")"), queries)
        assertEquals("https://archive.org/right.jpg", search.find(track.copy(title = "Another song of the album")))
        assertEquals(1, queries.size)
    }

    @Test
    fun prefersTheFirstOfficialReleaseOfTheSameRecording() = runBlocking {
        covers = setOf("live", "hits", "bootleg", "later", "album")
        recordings = """{"recordings":[
            {"title":"Song","length":300000,${credit("Artist")},"releases":[${release("live", "1990")}]},
            {"title":"Song Two","length":200000,${credit("Artist")},"releases":[${release("x", "1990")}]},
            {"title":"SONG (feat. Guest)","length":201000,${credit("Artist")},"releases":[
                ${release("hits", "1991", kinds = "\"Compilation\"")}, ${release("bootleg", "1992", status = "Bootleg")},
                ${release("later", "1999")}, ${release("no-cover", "1993")}, ${release("album", "1994")}]}]}"""
        val song = track.copy(artist = "Artist, Guest", album = null)
        assertEquals("https://archive.org/album.jpg", search.find(song))
        assertEquals("https://archive.org/later.jpg", search.find(song.copy(album = "Later")))
        assertEquals("recording:\"Song\" AND (artist:\"Artist, Guest\" OR artist:\"Artist\")", queries.first())
    }

    @Test
    fun remembersMissesButNotErrors() = runBlocking {
        failures = 2
        assertNull(search.find(track))
        assertEquals(2, queries.size)
        assertNull(search.find(track))
        assertEquals(2, queries.size)

        failures = 3
        assertTrue(resultOf { search.find(track.copy(album = "Else")) }.isFailure)
        assertNull(search.find(track.copy(album = "Else")))
        assertEquals(4, queries.size)
    }

    @Test
    fun untaggedSongsAreNotLookedUp() = runBlocking {
        assertNull(search.find(track.copy(artist = "Unknown Artist")))
        assertEquals(emptyList<String>(), asked)
    }
}
