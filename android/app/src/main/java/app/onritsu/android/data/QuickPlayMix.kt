package app.onritsu.android.data

import app.onritsu.android.data.db.OnritsuDao
import app.onritsu.android.data.db.TrackEntity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map

/** Some recently played songs among random others. The picks stay the same for a while. */
class QuickPlayMix(
    private val dao: OnritsuDao,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    private var picked: List<String> = emptyList()
    private var pickedAt = 0L

    @OptIn(ExperimentalCoroutinesApi::class)
    val tracks: Flow<List<TrackEntity>> = flow {
        if (nowMs() - pickedAt > KEEP_MS) picked = emptyList()
        emitAll(
            dao.observeTrackCount().distinctUntilChanged().flatMapLatest {
                if (picked.size < SIZE) {
                    // Songs found by a scan that is still running join at the end.
                    picked = extend(picked, dao.getRecentlyPlayedIds(RECENT), dao.getRandomTrackIds(SIZE * 2))
                    pickedAt = nowMs()
                }
                val order = picked
                dao.observeTracksByIds(order).map { rows ->
                    val byId = rows.associateBy { it.id }
                    order.mapNotNull { byId[it] }
                }
            },
        )
    }

    companion object {
        const val SIZE = 25
        const val RECENT = 10
        private const val KEEP_MS = 60L * 60L * 1000L

        fun extend(picked: List<String>, recent: List<String>, random: List<String>): List<String> {
            val fresh = (if (picked.isEmpty()) recent else emptyList()) + random
            val added = fresh.distinct().filter { it !in picked }.take(SIZE - picked.size)
            return picked + if (picked.isEmpty()) added.shuffled() else added
        }
    }
}
