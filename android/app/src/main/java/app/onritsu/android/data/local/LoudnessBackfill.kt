package app.onritsu.android.data.local

import android.content.Context
import android.net.Uri
import android.os.PowerManager
import app.onritsu.android.data.db.OnritsuDao
import app.onritsu.android.data.db.TrackEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Measures on-device songs one after the other in the background, most played first. */
class LoudnessBackfill(
    private val context: Context,
    private val dao: OnritsuDao,
    private val scope: CoroutineScope,
    private val analyzer: LocalLoudnessAnalyzer,
    private val isEnabled: () -> Boolean,
) {
    private var job: Job? = null

    /** Failed files get one attempt per app start, up to [MAX_FAILURES]. */
    private val triedNow = HashSet<String>()

    @Synchronized
    fun start() {
        if (!isEnabled() || job?.isActive == true) return
        job = scope.launch {
            while (true) {
                val waiting = dao.getTracksWithoutLoudness(MAX_FAILURES).filter { it.attemptKey() !in triedNow }
                if (waiting.isEmpty()) return@launch
                for (track in waiting) {
                    if (!isEnabled() || isPowerSaving()) return@launch
                    triedNow += track.attemptKey()
                    val uri = track.localUri?.let { Uri.parse(it) } ?: continue
                    val gain = analyzer.replayGainDb(uri)
                    if (gain != null) {
                        dao.setLoudness(track.id, gain, track.fileSize, track.fileModifiedAt)
                    } else {
                        dao.addLoudnessFailure(track.id)
                    }
                }
            }
        }
    }

    private fun TrackEntity.attemptKey() = "$id|$fileSize|$fileModifiedAt"

    private fun isPowerSaving(): Boolean =
        context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true

    private companion object {
        const val MAX_FAILURES = 3
    }
}
