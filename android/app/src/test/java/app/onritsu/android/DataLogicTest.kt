package app.onritsu.android

import app.onritsu.android.data.AudioMath
import app.onritsu.android.data.LrcParser
import app.onritsu.android.data.TrackGrouping
import app.onritsu.android.data.api.OnritsuApiClient
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.data.local.LocalScanner
import app.onritsu.android.data.local.LocalWaveformGenerator
import app.onritsu.android.ui.formatMs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DataLogicTest {
    private fun sampleTrack(
        id: String,
        title: String = "Track",
        artist: String = "Artist",
        album: String? = null,
        albumArtist: String? = null,
        relPath: String = "a.opus",
        durationMs: Long = 180_000L,
        format: String = "opus",
    ) = TrackEntity(
        id = id,
        source = "local",
        relPath = relPath,
        format = format,
        durationMs = durationMs,
        title = title,
        artist = artist,
        albumArtist = albumArtist,
        album = album,
    )

    @Test
    fun parsesSyncedLrcTimestampsMatchingServer() {
        val raw = "[ar:Ado]\n[00:12.50]First line\n[01:05.00][01:10.25]Chorus\n"
        val lines = LrcParser.parse(raw)
        assertEquals(3, lines.size)
        assertEquals(12.5, lines[0].t, 1e-4)
        assertEquals("First line", lines[0].text)
        assertEquals(65.0, lines[1].t, 1e-4)
        assertEquals("Chorus", lines[2].text)
    }

    @Test
    fun computesEvenVolumeGainAndAndroidSplit() {
        assertEquals(-6.0, AudioMath.computeEvenVolumeGainDb(-8.0, -0.5), 1e-4)
        assertEquals(2.0, AudioMath.computeEvenVolumeGainDb(-20.0, -3.0), 1e-4)
        assertEquals(10.0, AudioMath.computeEvenVolumeGainDb(-35.0, -20.0), 1e-4)

        val (cutScale, cutBoost) = AudioMath.splitGainForAndroid(-6.0)
        assertTrue(cutScale in 0.49f..0.51f)
        assertEquals(0, cutBoost)

        val (boostScale, boostMb) = AudioMath.splitGainForAndroid(4.5)
        assertEquals(1.0f, boostScale, 1e-4f)
        assertEquals(450, boostMb)
    }

    @Test
    fun snapsPlaybackSpeedWithSticky1x() {
        assertEquals(1.0f, AudioMath.snapSpeed(0.98f), 1e-4f)
        assertEquals(1.0f, AudioMath.snapSpeed(1.02f), 1e-4f)
        assertEquals(1.25f, AudioMath.snapSpeed(1.24f), 1e-4f)
        assertEquals(0.5f, AudioMath.snapSpeed(0.2f), 1e-4f)
        assertEquals(2.0f, AudioMath.snapSpeed(3.0f), 1e-4f)
    }

    @Test
    fun deduplicatesOverlappingLocalSourcesPreferringFirst() {
        val imported = sampleTrack("local_imp_1", relPath = "Imported/song.opus", durationMs = 180_200L)
        val mediaStore = sampleTrack("local_ms_1", relPath = "Music/song.opus", durationMs = 180_900L)
        val distinct = sampleTrack("local_ms_2", relPath = "Music/other.opus", durationMs = 120_000L)
        val deduped = LocalScanner.deduplicateTracks(listOf(imported, mediaStore, distinct))
        assertEquals(listOf("local_imp_1", "local_ms_2"), deduped.map { it.id })
    }

    @Test
    fun groupsAlbumsByNameArtistAndIsSinglesWithoutMerging() {
        val t1 = sampleTrack("1", artist = "Artist A", album = "Greatest Hits")
        val t2 = sampleTrack("2", artist = "Artist B", album = "Greatest Hits")
        val t3 = sampleTrack("3", artist = "Artist A", album = "Singles")
        val t4 = sampleTrack("4", artist = "Artist A", album = null)
        val groups = TrackGrouping.groupAlbums(listOf(t1, t2, t3, t4))
        assertEquals(4, groups.size)
        assertTrue(groups.any { it.key.name == "Greatest Hits" && it.key.artist == "Artist A" })
        assertTrue(groups.any { it.key.name == "Greatest Hits" && it.key.artist == "Artist B" })
        assertTrue(groups.any { it.key.name == "Singles" && !it.key.isSingles })
        assertTrue(groups.any { it.key.name == "Singles" && it.key.isSingles })
    }

    @Test
    fun mapsQueueStartIndexAccuratelyAfterFilteringUnplayableTracks() {
        val t0 = sampleTrack("t0")
        val t1 = sampleTrack("t1")
        val t2 = sampleTrack("t2")
        val t3 = sampleTrack("t3")
        // Suppose t0 and t1 were unplayable and filtered out, user tapped t2 (original index 2).
        val mapped = TrackGrouping.mapStartIndexAfterFilter(
            original = listOf(t0, t1, t2, t3),
            filtered = listOf(t2, t3),
            startIndex = 2,
        )
        assertEquals(0, mapped)
        // If user tapped unplayable t1, falls forward to next playable t2 (filtered index 0).
        val mappedForward = TrackGrouping.mapStartIndexAfterFilter(
            original = listOf(t0, t1, t2, t3),
            filtered = listOf(t2, t3),
            startIndex = 1,
        )
        assertEquals(0, mappedForward)
    }

    @Test
    fun parsesServerJsonApiErrorsCleanly() {
        assertEquals(
            "invalid_credentials",
            OnritsuApiClient.parseApiError(401, """{"error":"invalid_credentials"}"""),
        )
        assertEquals("HTTP 502", OnritsuApiClient.parseApiError(502, ""))
    }

    @Test
    fun normalizesLocalWaveformEnvelopeWithContrast() {
        val raw = DoubleArray(LocalWaveformGenerator.BUCKETS) { idx ->
            if (idx < LocalWaveformGenerator.BUCKETS / 2) 100.0 else 900.0
        }
        val peaks = LocalWaveformGenerator.normalizeEnvelope(raw)
        assertEquals(LocalWaveformGenerator.BUCKETS, peaks.size)
        assertTrue(peaks.last() > peaks.first())
        assertTrue(peaks.all { it in 0.1f..1.0f })
    }

    @Test
    fun formatsDurationsIncludingLongHourTracks() {
        assertEquals("0:00", formatMs(0L))
        assertEquals("0:09", formatMs(9_000L))
        assertEquals("4:12", formatMs(252_000L))
        assertEquals("1:05:03", formatMs(3_903_000L))
    }
}
