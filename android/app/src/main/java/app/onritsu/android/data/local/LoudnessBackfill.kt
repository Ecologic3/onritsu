package app.onritsu.android.data.local

import android.content.Context
import android.net.Uri
import android.os.PowerManager
import app.onritsu.android.data.db.OnritsuDao
import app.onritsu.android.data.db.TrackEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Measures loudness and waveform of on-device songs one after the other in the background, most
 * played first.
 */
class LoudnessBackfill(
    private val context: Context,
    private val dao: OnritsuDao,
    private val scope: CoroutineScope,
    private val waveforms: LocalWaveforms,
    private val analyze: suspend (Uri) -> AudioAnalysis?,
    private val isEnabled: () -> Boolean,
) {
    private var job: Job? = null

    /** Failed files get one attempt per app start, up to [MAX_FAILURES]. */
    private val triedNow = HashSet<String>()

    @Synchronized
    fun start() {
        if (!isEnabled() || job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            while (true) {
                val waiting = dao.getAnalyzableTracks(MAX_FAILURES)
                    .filter { (it.replayGainDb == null || !waveforms.has(it.id)) && it.attemptKey() !in triedNow }
                if (waiting.isEmpty()) return@launch
                for (track in waiting) {
                    if (!isEnabled() || isPowerSaving()) return@launch
                    triedNow += track.attemptKey()
                    val uri = track.localUri?.let { Uri.parse(it) } ?: continue
                    // Played in the meantime, which measures a song at once.
                    val row = dao.getTrackById(track.id) ?: continue
                    if (row.replayGainDb == null || !waveforms.has(row.id)) measure(row, uri)
                }
            }
        }
    }

    /** The waveform of the file at [uri], measured now if that has not happened yet. */
    suspend fun waveformOf(track: TrackEntity, uri: Uri): List<Float>? = withContext(Dispatchers.IO) {
        waveforms.read(track.id)
            ?: measure(dao.getTrackById(track.id) ?: track, uri)?.let { LocalWaveforms.toPeaks(it) }
    }

    private suspend fun measure(track: TrackEntity, uri: Uri): ByteArray? {
        val result = analyze(uri)
        if (track.source == "local") {
            val gain = result?.gainDb
            if (gain != null) {
                dao.setLoudness(track.id, gain, track.fileSize, track.fileModifiedAt)
            } else {
                dao.addLoudnessFailure(track.id)
            }
            // Replaced while it was measured.
            if (dao.getTrackById(track.id)?.attemptKey() != track.attemptKey()) return null
        }
        return result?.waveform?.also { waveforms.write(track.id, it) }
    }

    private fun TrackEntity.attemptKey() = "$id|$fileSize|$fileModifiedAt"

    private fun isPowerSaving(): Boolean =
        context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true

    private companion object {
        const val MAX_FAILURES = 3
    }
}
