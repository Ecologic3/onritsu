package app.onritsu.android.data

import app.onritsu.android.data.api.OnritsuApiClient
import app.onritsu.android.data.db.LyricsCacheEntity
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.Charset

class LyricsTest : AndroidDataTest() {
    private val requested = mutableListOf<String>()

    /** Null stands for a connection that fails. */
    private var answers: (String) -> Pair<Int, String>? = { 404 to "{}" }
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val path = chain.request().url.encodedPath
        requested += path
        val (code, body) = answers(path) ?: throw java.io.IOException("unreachable")
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
            .body(body.toResponseBody("application/json".toMediaType())).build()
    }
    private val track = localTrack("1", title = "Song", durationMs = 200_000L)

    // Encodings

    @Test
    fun readsEveryUnicodeForm() {
        val text = "[00:01.00]Příliš žluťoučký 春"
        assertEquals(text, LyricsText.decode(text.toByteArray(), "en"))
        assertEquals(text, LyricsText.decode(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + text.toByteArray(), "en"))
        assertEquals(text, LyricsText.decode(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + text.toByteArray(Charsets.UTF_16LE), "en"))
        assertEquals(text, LyricsText.decode(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + text.toByteArray(Charsets.UTF_16BE), "en"))
    }

    @Test
    fun readsOldEncodings() {
        val japanese = "[00:01.00]夢ならばどれほどよかったでしょう"
        val shiftJis = japanese.toByteArray(Charset.forName("Shift_JIS"))
        assertEquals(japanese, LyricsText.decode(shiftJis, "sk"))
        assertEquals(japanese, LyricsText.decode(shiftJis, "ja"))
        val slovak = "Kôň pije vodu, ľúbim ťa, žiaľ"
        assertEquals(slovak, LyricsText.decode(slovak.toByteArray(Charset.forName("windows-1250")), "sk"))
        val french = "Où est l'été"
        assertEquals(french, LyricsText.decode(french.toByteArray(Charset.forName("windows-1252")), "fr"))
        assertEquals("a\nb\nc", LyricsText.decode("a\r\nb\rc".toByteArray(), "en"))
    }

    // Timestamps

    @Test
    fun onlyLeadingTimestampsCount() {
        val lines = LrcParser.parse("[ar:Artist]\n[00:12.50][01:02]Chorus [00:99.00] text\n[00:01.250] First\nplain")
        assertEquals(listOf(1.25, 12.5, 62.0), lines.map { it.t })
        assertEquals(listOf("First", "Chorus [00:99.00] text", "Chorus [00:99.00] text"), lines.map { it.text })
    }

    @Test
    fun aFileWithoutTimestampsIsPlainText() {
        assertEquals("local_txt", LyricsSource.fromFile("one\ntwo")!!.source)
        assertEquals("one\ntwo", LyricsSource.fromFile("one\ntwo\n")!!.plain)
        assertEquals("local_lrc", LyricsSource.fromFile("[00:01.00]one")!!.source)
        assertNull(LyricsSource.fromFile(" \n"))
    }

    // LRCLIB

    private fun hit(duration: Double?, synced: String? = "[00:01.00]x", plain: String? = null) =
        LrclibClient.Hit(duration = duration, syncedLyrics = synced, plainLyrics = plain)

    @Test
    fun aSearchHitNeedsAFittingLength() {
        assertNull(LrclibClient.bestHit(listOf(hit(260.0), hit(null)), 200_000L))
        assertEquals(201.0, LrclibClient.bestHit(listOf(hit(260.0), hit(203.0), hit(201.0)), 200_000L)!!.duration!!, 0.0)
        // Synced lyrics win over a slightly closer length, empty entries never do.
        val best = LrclibClient.bestHit(listOf(hit(200.0, synced = null, plain = "x"), hit(202.0), hit(200.0, null)), 200_000L)
        assertEquals(202.0, best!!.duration!!, 0.0)
    }

    private fun source(prefs: Prefs, dao: app.onritsu.android.data.db.OnritsuDao): LyricsSource {
        val api = OnritsuApiClient({ "" }, { null }, clientBuilder = http)
        return LyricsSource(context, dao, api, prefs)
    }

    @Test
    fun resultsAreCachedButNetworkErrorsAreNot() = runBlocking {
        val db = inMemoryDatabase()
        val dao = db.dao()
        val prefs = Prefs(context).apply { allowLrclib = true }
        val lyrics = source(prefs, dao)

        answers = { null }
        assertFalse(lyrics.fetch(track).found)
        assertNull(dao.getCachedLyrics(track.id))

        answers = { path ->
            if (path == "/api/get") 404 to "{}" else 200 to """[{"duration":201,"syncedLyrics":"[00:01.00]Hello"}]"""
        }
        assertEquals("Hello", lyrics.fetch(track).synced.single().text)
        requested.clear()
        assertEquals("Hello", lyrics.fetch(track).synced.single().text)
        assertEquals(emptyList<String>(), requested)

        prefs.allowLrclib = false
        assertFalse(lyrics.fetch(track).found)
        assertEquals(emptyList<String>(), requested)
        db.close()
    }

    @Test
    fun nothingIsAskedOnlineUnlessItIsSwitchedOn() = runBlocking {
        val db = inMemoryDatabase()
        val prefs = Prefs(context).apply { allowLrclib = false }
        assertFalse(source(prefs, db.dao()).fetch(track).found)
        assertEquals(emptyList<String>(), requested)
        db.close()
    }

    @Test
    fun aFileNextToTheSongWins() = runBlocking {
        val db = inMemoryDatabase()
        val file = File(context.cacheDir, "song.lrc").apply { writeText("[00:02.00]From file") }
        val prefs = Prefs(context).apply { allowLrclib = true }
        val found = source(prefs, db.dao()).fetch(track.copy(lyricsUri = android.net.Uri.fromFile(file).toString()))
        assertEquals("From file", found.synced.single().text)
        assertEquals(emptyList<String>(), requested)
        db.close()
    }

    @Test
    fun songsWithoutLyricsAreAskedForAgainAfterADay() {
        val missing = LyricsCacheEntity(
            trackId = "1", source = "lrclib", found = false, instrumental = false,
            syncedJson = null, plain = null, fetchedAt = 1_000L,
        )
        assertTrue(LyricsSource.isFresh(missing, 1_000L + 86_399L))
        assertFalse(LyricsSource.isFresh(missing, 1_000L + 86_400L))
        assertTrue(LyricsSource.isFresh(missing.copy(found = true), 1_000L + 900_000L))
    }
}
