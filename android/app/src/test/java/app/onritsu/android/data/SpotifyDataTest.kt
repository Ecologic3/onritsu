package app.onritsu.android.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.File

/** Both apps and the server have to understand the same data in the same way. */
class SpotifyDataTest {
    private fun web(name: String) = File("../../web/src/lib/$name")

    private fun source(name: String, content: String) = SpotifyData.Source(name) { content.byteInputStream() }

    @Test
    fun readsTheSampleLikeTheWebApp() {
        val data = SpotifyData.read(listOf(SpotifyData.Source("my_spotify_data.zip") { web("spotify.sample.zip").inputStream() }))
        assertEquals(Json.parseToJsonElement(web("spotify.sample.json").readText()), Json.encodeToJsonElement(data))
    }

    @Test
    fun readsSingleFilesInAnyOrder() {
        val data = SpotifyData.read(
            listOf(
                source("StreamingHistory0.json", """[{"endTime":"2024-05-02 10:15","artistName":"Vela","trackName":"Glass","msPlayed":40000},{"endTime":"never","artistName":"Vela","trackName":"Glass","msPlayed":40000}]"""),
                source("Userdata.json", """{"tracks":[{"track":"Not","artist":"Read"}]}"""),
                source("YourLibrary.json", """{"tracks":[{"artist":"Vela","track":"Glass"}],"albums":null}"""),
            ),
        )
        assertEquals(listOf(listOf("Glass", "Vela", null)), data.songs)
        assertEquals(listOf(0), data.favorites)
        assertEquals(listOf(listOf(0L, 1_714_644_900L, 40_000L, 0L)), data.plays.map { it.toList() })
    }

    @Test
    fun saysWhenThereIsNothingToImport() {
        fun error(name: String, content: String) =
            assertThrows(UserMessageException::class.java) { SpotifyData.read(listOf(source(name, content))) }.message
        assertEquals("No Spotify data", error("Userdata.json", "{}"))
        assertEquals("No Spotify data", error("YourLibrary.json", """{"tracks":[{"track":"Glass"}]}"""))
        assertEquals("Unsupported format", error("photo.zip", "nope"))
        assertEquals("Unsupported format", error("Playlist1.json", "{"))
    }

    @Test
    fun findsSongsLikeTheServer() {
        val vectors = Json.parseToJsonElement(web("wanted.vectors.json").readText()).jsonObject
        fun rows(name: String) = vectors[name]!!.jsonArray.map { it.jsonArray }
        for ((title, expected) in rows("titles")) {
            assertEquals("$title", expected.jsonPrimitive.content, SongMatcher.plainTitleKey(title.jsonPrimitive.content))
        }
        for ((name, expected) in rows("artists")) {
            assertEquals("$name", expected.jsonArray.map { it.jsonPrimitive.content }, SongMatcher.artistKeys(name.jsonPrimitive.content))
        }
        val library = rows("library").map { row -> row.map { it.jsonPrimitive.contentOrNull } }
        val matcher = SongMatcher(library.indices.toList()) { i ->
            library[i].let { (title, artist, album, albumArtist) -> SongMatcher.Name(title!!, artist!!, album, albumArtist) }
        }
        for (song in rows("songs")) {
            val (title, artist, album) = song.map { it.jsonPrimitive.contentOrNull }
            assertEquals("$song", song[3].jsonPrimitive.intOrNull, matcher.find(title!!, artist!!, album))
        }
    }
}
