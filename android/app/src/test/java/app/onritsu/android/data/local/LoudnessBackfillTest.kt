package app.onritsu.android.data.local

import android.net.Uri
import app.onritsu.android.data.AndroidDataTest
import app.onritsu.android.data.db.TrackEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.util.Collections

class LoudnessBackfillTest : AndroidDataTest() {
    private val db = inMemoryDatabase()
    private val dao = db.dao()
    private val waveforms = LocalWaveforms(context)
    private val work = Job()
    private val measured: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private var evenVolume = true
    private val waveform = ByteArray(WaveformMeter.BUCKETS) { (it + 1).toByte() }
    private val backfill = LoudnessBackfill(
        context = context,
        dao = dao,
        scope = CoroutineScope(Dispatchers.IO + work),
        waveforms = waveforms,
        analyze = { uri ->
            val name = uri.lastPathSegment!!
            measured += name
            if (name == "broken") null else AudioAnalysis(gainDb = -3.0, waveform = waveform)
        },
        isEnabled = { evenVolume },
    )

    @After
    fun closeDatabase() = db.close()

    private fun song(id: String, gain: Double?) = TrackEntity(
        id = id, source = "local", localUri = "file:///$id", relPath = id, format = "mp3",
        durationMs = 1_000L, title = id, artist = "x", replayGainDb = gain,
    )

    private suspend fun run() {
        backfill.start()
        work.children.toList().joinAll()
    }

    @Test
    fun songsMeasuredByAnOlderVersionGetTheNewWaveformOnce() = runBlocking {
        dao.insertTracks(listOf(song("old", -5.0), song("new", null), song("broken", null)))
        // 96 values made from the size of the packets.
        File(context.filesDir, "local_waveforms/old.bin").writeBytes(ByteArray(96) { 9 })
        assertNull(waveforms.read("old"))

        run()
        assertEquals(setOf("old", "new", "broken"), measured.toSet())
        assertEquals(3, measured.size)
        assertEquals(LocalWaveforms.toPeaks(waveform), waveforms.read("old"))
        assertEquals(1 / 255f, waveforms.read("new")!!.first())
        assertNull(waveforms.read("broken"))
        assertEquals(-3.0, dao.getTrackById("new")!!.replayGainDb!!, 0.0)

        measured.clear()
        run()
        assertEquals(emptyList<String>(), measured)
    }

    @Test
    fun aPlayedSongIsMeasuredAtOnceEvenWithoutEvenVolume() = runBlocking {
        evenVolume = false
        dao.insertTracks(listOf(song("a", null)))
        run()
        assertEquals(emptyList<String>(), measured)
        val peaks = backfill.waveformOf(dao.getTrackById("a")!!, Uri.parse("file:///a"))
        assertEquals(LocalWaveforms.toPeaks(waveform), peaks)
        assertEquals(-3.0, dao.getTrackById("a")!!.replayGainDb!!, 0.0)
        assertEquals(peaks, backfill.waveformOf(dao.getTrackById("a")!!, Uri.parse("file:///a")))
        assertEquals(listOf("a"), measured)
        assertNull(backfill.waveformOf(song("broken", null), Uri.parse("file:///broken")))
    }
}
