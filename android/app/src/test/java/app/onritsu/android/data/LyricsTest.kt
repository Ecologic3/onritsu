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

    @Test
    fun sameAnswersAsTheServerForOldEncodings() {
        val slovak = "[00:01.00]Môj život, čo láska dá\n[00:02.00]Žltý kôň spí\n"
        val polish = "Był sobie król, a że się bał, poszedł z nią"
        val french = "¿Qué? À la mère, un cœur d'été, très près de l'hôtel"
        for ((charset, text) in listOf("windows-1250" to slovak, "windows-1250" to polish, "windows-1252" to french)) {
            // Between these two the bytes decide, not the language of the phone.
            for (phone in listOf("en", "sk")) {
                assertEquals(text, LyricsText.decode(text.toByteArray(Charset.forName(charset)), phone))
            }
        }
        val damaged = slovak.toByteArray() + 0xC5.toByte()
        assertTrue(LyricsText.decode(damaged, "sk")!!.startsWith(slovak))
        // Cyrillic on an English phone: nothing tells which encoding it is.
        assertNull(LyricsText.decode("Песня о любви".toByteArray(Charset.forName("windows-1251")), "en"))
        assertEquals("Песня о любви", LyricsText.decode("Песня о любви".toByteArray(Charset.forName("windows-1251")), "ru"))
    }

    // Timestamps

    @Test
    fun onlyLeadingTimestampsCount() {
        val lines = LrcParser.parse("[ar:Artist]\n[00:12.50][01:02]Chorus [00:99.00] text\n[00:01.250] First\nplain")
        assertEquals(listOf(1.25, 12.5, 62.0), lines.map { it.t })
        assertEquals(listOf("First", "Chorus [00:99.00] text", "Chorus [00:99.00] text"), lines.map { it.text })
    }

    /** A positive offset shows the lines earlier, wherever in the file it is. */
    @Test
    fun theOffsetMovesEveryLine() {
        fun times(offset: String) = LrcParser.parse("[00:00.20]a\n$offset\n[00:10.00][01:00.00]b").map { it.t }
        assertEquals(listOf(0.0, 9.5, 59.5), times("[offset:500]"))
        assertEquals(listOf(0.0, 9.5, 59.5), times("[Offset: +500 ]"))
        assertEquals(listOf(1.7, 11.5, 61.5), times("[offset:-1500]"))
        assertEquals(listOf(0.2, 10.0, 60.0), times("[offset:soon]"))
    }

    @Test
    fun timesOfSingleWordsAreNotShown() {
        val lines = LrcParser.parse("[00:12.00]<00:12.00> When <00:12.50> the  <00:13> sun\n[00:15.00]Hel<00:15.20>lo\n[00:16.00]I <3  you")
        assertEquals(listOf("When the sun", "Hello", "I <3  you"), lines.map { it.text })
    }

    @Test
    fun aSmallFileCannotBecomeAHugeText() {
        val stamps = List(60_000) { "[00:01.00]" }.joinToString("")
        assertEquals(List(50) { "again" }, LrcParser.parse(stamps + "again").map { it.text })

        val fifty = stamps.take(50 * 10)
        assertEquals(5_000, LrcParser.parse(List(200) { fifty + "x" }.joinToString("\n")).size)
        assertEquals(5_000, LrcParser.parse(List(200) { fifty }.joinToString("\n")).size)

        val long = "\u017e".repeat(50_000)
        val lines = LrcParser.parse("[00:00.50]first\n$fifty$long\n[00:02.00]last")
        assertEquals(listOf("first") + List(10) { long }, lines.map { it.text })
    }

    @Test
    fun aFileWithoutTimestampsIsPlainText() {
        assertEquals("local_txt", LyricsSource.fromFile("one\ntwo")!!.source)
        assertEquals("one\ntwo", LyricsSource.fromFile("one\ntwo\n")!!.plain)
        assertEquals("local_lrc", LyricsSource.fromFile("[00:01.00]one")!!.source)
        assertNull(LyricsSource.fromFile(" \n"))
    }

    // LRCLIB

    private fun hit(
        duration: Double?,
        synced: String? = "[00:01.00]x",
        plain: String? = null,
        title: String = "Song",
        artist: String = "Artist",
    ) = LrclibClient.Hit(title, artist, duration, syncedLyrics = synced, plainLyrics = plain)

    private fun best(vararg hits: LrclibClient.Hit) = LrclibClient.bestHit(hits.toList(), track)

    @Test
    fun aSearchHitNeedsAFittingLength() {
        assertNull(best(hit(260.0), hit(null)))
        assertEquals(201.0, best(hit(260.0), hit(203.0), hit(201.0))!!.duration!!, 0.0)
        // Synced lyrics win over a slightly closer length, empty entries never do.
        assertEquals(202.0, best(hit(200.0, synced = null, plain = "x"), hit(202.0), hit(200.0, null))!!.duration!!, 0.0)
        assertNull(LrclibClient.bestHit(listOf(hit(200.0)), track.copy(durationMs = 0L)))
    }

    @Test
    fun aSearchHitMustBeTheSameSongOfTheSameArtist() {
        val wrong = arrayOf(hit(240.0), hit(200.0, artist = "Somebody"), hit(200.0, title = "Song Two"))
        assertNull(best(*wrong))
        val nearest = hit(199.0, title = "SONG (feat. Guest)", artist = "Artist, Guest")
        assertEquals(nearest, best(wrong[0], hit(202.5), nearest))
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
            if (path == "/api/get") 404 to "{}" else 200 to """[{"trackName":"Song","artistName":"Artist","duration":201,"syncedLyrics":"[00:01.00]Hello"}]"""
        }
        assertEquals("Hello", lyrics.fetch(track).synced.single().text)
        requested.clear()
        assertEquals("Hello", lyrics.fetch(track).synced.single().text)
        assertEquals(emptyList<String>(), requested)

        // Edited tags can mean another song.
        dao.insertTracks(listOf(track.copy(updatedAt = System.currentTimeMillis() / 1000L + 5L)))
        assertEquals("Hello", lyrics.fetch(track).synced.single().text)
        assertEquals(listOf("/api/get", "/api/search"), requested)
        requested.clear()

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
