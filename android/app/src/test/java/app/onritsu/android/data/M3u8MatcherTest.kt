package app.onritsu.android.data

import org.junit.Assert.assertEquals
import org.junit.Test
import java.text.Normalizer

class M3u8MatcherTest {
    private fun song(relPath: String, artist: String, title: String, durationMs: Long = 200_000L) =
        localTrack(relPath, title = title, artist = artist, relPath = relPath, durationMs = durationMs)

    private val library = listOf(
        song("ArtistA/Debut/01 - Intro.mp3", "ArtistA", "Intro"),
        song("ArtistB/Debut/01 - Intro.mp3", "ArtistB", "Intro"),
        song("ArtistA/Debut/02 - Rain.flac", "ArtistA", "Rain"),
        song("Yoru/夜に駆ける.opus", "YOASOBI", "夜に駆ける"),
        song("Mix/100% Real.mp3", "Someone", "100% Real"),
    )

    private fun match(vararg lines: String) = M3u8Matcher(library).match(lines.joinToString("\n"))

    private fun matched(vararg lines: String) = match(*lines).trackIds

    @Test
    fun matchesPathsWrittenOnOtherSystems() {
        val rain = listOf("ArtistA/Debut/02 - Rain.flac")
        assertEquals(rain, matched("ArtistA/Debut/02 - Rain.flac"))
        assertEquals(rain, matched("""C:\Users\Me\Music\ArtistA\Debut\02 - Rain.flac"""))
        assertEquals(rain, matched("../music/ArtistA/Debut/02 - Rain.flac"))
        assertEquals(rain, matched("file:///home/me/Music/ArtistA/Debut/02%20-%20Rain.flac"))
        assertEquals(rain, matched("artista/debut/02 - rain.FLAC"))
        assertEquals(listOf("Yoru/夜に駆ける.opus"), matched("\uFEFF#EXTM3U", "Yoru/夜に駆ける.opus"))
        assertEquals(listOf("Mix/100% Real.mp3"), matched("Mix/100% Real.mp3"))
    }

    @Test
    fun theFolderDecidesBetweenEqualNames() {
        assertEquals(listOf("ArtistB/Debut/01 - Intro.mp3"), matched("/sdcard/Music/ArtistB/Debut/01 - Intro.mp3"))
    }

    @Test
    fun anAmbiguousEntryStaysUnmatched() {
        val result = match("#EXTM3U", "01 - Intro.mp3")
        assertEquals(emptyList<String>(), result.trackIds)
        assertEquals(listOf("01 - Intro.mp3"), result.unmatched)
    }

    @Test
    fun theDisplayedNameDecidesBetweenEqualNames() {
        assertEquals(listOf("ArtistB/Debut/01 - Intro.mp3"), matched("#EXTINF:200,ArtistB - Intro", "01 - Intro.mp3"))
    }

    @Test
    fun anotherArtistsFolderIsNoMatch() {
        val only = listOf(song("ArtistA/Debut/01 - Intro.mp3", "ArtistA", "Intro"))
        val result = M3u8Matcher(only).match("ArtistZ/Other/01 - Intro.mp3")
        assertEquals(listOf("ArtistZ/Other/01 - Intro.mp3"), result.unmatched)
    }

    @Test
    fun anotherFormatOfTheSameFileMatches() {
        assertEquals(listOf("ArtistA/Debut/02 - Rain.flac"), matched("ArtistA/Debut/02 - Rain.mp3"))
    }

    @Test
    fun artistAndTitleMatchWhenThePathIsUnknown() {
        assertEquals(listOf("ArtistA/Debut/02 - Rain.flac"), matched("#EXTINF:201,ArtistA - Rain", "x/9f3a.mp3"))
        // A length far off means another version.
        assertEquals(emptyList<String>(), matched("#EXTINF:320,ArtistA - Rain", "x/9f3a.mp3"))
    }

    @Test
    fun repeatedEntriesAreAddedOnce() {
        assertEquals(1, matched("ArtistA/Debut/02 - Rain.flac", "ArtistA/Debut/02 - Rain.flac").size)
    }

    // The cases of the server's own tests, so both keep giving the same answer.

    @Test
    fun sameAnswersAsTheServerForForeignFolders() {
        val library = listOf(
            song("ArtA/One/01 - Intro.wav", "ArtA", "Intro"),
            song("ArtA/CD1/02 - Outro.wav", "ArtA", "Outro"),
            song("ArtB/Two/03 - Same.wav", "ArtB", "Same"),
            song("ArtC/Two/03 - Same.wav", "ArtC", "Same"),
            song("Solo/Hit/Unique.wav", "Solo", "Unique"),
        )
        val foreign = M3u8Matcher(library).match(
            "#EXTM3U\nArtistZ/01 - Intro.wav\nArtistZ/Album/CD1/02 - Outro.wav\n03 - Same.wav\nTwo/03 - Same.wav\n" +
                "#EXTINF:3,Someone Else - Unique\nUnique.wav\n",
        )
        assertEquals(emptyList<String>(), foreign.trackIds)
        assertEquals(5, foreign.unmatched.size)
        val known = M3u8Matcher(library).match(
            "/mnt/old/ArtA/One/01 - Intro.wav\n../ArtC/Two/03 - Same.wav\n#EXTINF:0,ArtB - Same\n03 - Same.wav\nUnique.wav\n",
        )
        assertEquals(listOf(library[0], library[3], library[2], library[4]).map { it.id }, known.trackIds)
    }

    @Test
    fun sameAnswersAsTheServerForPathForms() {
        val nested = listOf("Album/Song.wav", "Band/Album/Song.wav", "Song.wav").map { song(it, "", "Song") }
        assertEquals(
            listOf("Song.wav", "Album/Song.wav", "Band/Album/Song.wav"),
            M3u8Matcher(nested).match("Song.wav\nAlbum/Song.wav\n/x/Band/Album/Song.wav\n").trackIds,
        )
        val decomposed = Normalizer.normalize("Žlutý/Kůň č. 1.wav", Normalizer.Form.NFD)
        val paths = listOf(
            "Band/First Song.wav", "Band/100% Love.wav", "Band/50%25 Off.wav", "Band/C# Minor.wav", decomposed, "Band/Converted.wav",
        )
        val result = M3u8Matcher(paths.map { song(it, "", it) }).match(
            "\uFEFFD:\\Music\\Band\\First Song.wav\r\nBand/100% Love.wav\r\nBand/50%25 Off.wav\r\n" +
                "file:///C:/Music/Band/C%23%20Minor.wav\r\n" +
                "file://localhost/srv/%C5%BDlut%C3%BD/K%C5%AF%C5%88%20%C4%8D.%201.wav\r\nBand/Converted.mp3\r\n",
        )
        assertEquals(paths, result.trackIds)
    }

    @Test
    fun sameAnswersAsTheServerForDisplayedNames() {
        val library = listOf(
            song("x/1.wav", "AC/DC", "T.N.T.", durationMs = 1_000L),
            song("x/2.wav", "Twin", "Take", durationMs = 1_000L),
            song("x/3.wav", "Twin", "Take", durationMs = 1_000L),
        )
        val result = M3u8Matcher(library).match(
            "#EXTM3U\n#EXTINF:0 group=\"a, b\",AC/DC - TNT\n#EXTVLCOPT:network-caching=1000\nhttp://host/stream/9.mp3?id=1\n" +
                "#EXTINF:215,AC/DC - TNT\nlive.mp3\n#EXTINF:0,Twin - Take\ntake.mp3\n#EXTINF:0,Take\nother.mp3\n",
        )
        assertEquals(listOf("x/1.wav"), result.trackIds)
        assertEquals(listOf("live.mp3", "take.mp3", "other.mp3"), result.unmatched)
    }

    @Test
    fun aMadeUpDisplayTextIsNotReadForever() {
        assertEquals(listOf("ArtistA/Debut/02 - Rain.flac"), matched("#EXTINF:201,ArtistA - Rain" + "!".repeat(486), "x/9f3a.mp3"))
        assertEquals(emptyList<String>(), matched("#EXTINF:201,ArtistA - Rain" + "!".repeat(487), "x/9f3a.mp3"))
        assertEquals(emptyList<String>(), matched("#EXTINF:201," + "a - ".repeat(200_000), "x/9f3a.mp3"))

        fun findsArtistWithDashes(dashes: Int): Boolean {
            val artist = List(dashes + 1) { "a" }.joinToString(" - ")
            val matcher = M3u8Matcher(listOf(song("lib/one.mp3", artist, "Rain")))
            return matcher.match("#EXTINF:0,$artist - Rain\nx/9f3a.mp3").trackIds.isNotEmpty()
        }
        assertEquals(true, findsArtistWithDashes(7))
        assertEquals(false, findsArtistWithDashes(8))
    }
}
