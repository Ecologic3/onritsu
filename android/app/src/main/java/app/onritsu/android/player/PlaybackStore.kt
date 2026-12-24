package app.onritsu.android.player

import android.content.Context
import android.util.AtomicFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/** The queue on disk. Tracks are stored by id and looked up again, so edits and removals show. */
@Serializable
data class SavedQueue(
    val trackIds: List<String>,
    /** Slot numbers in unshuffled order, empty while shuffle is off. */
    val sourceOrder: List<Int> = emptyList(),
    /** Slot numbers heard before the current one in this round. */
    val played: List<Int> = emptyList(),
)

/** The list the queue was started from. [key] stays the same when the list is renamed. */
data class PlaySource(val key: String, val name: String)

/** Remembers the queue, position, shuffle and repeat across service restarts and process death. */
class PlaybackStore(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("onritsu_playback", Context.MODE_PRIVATE)
    private val file = AtomicFile(File(context.applicationContext.filesDir, "playback_queue.json"))

    var shuffle: Boolean
        get() = sp.getBoolean("shuffle", false)
        set(value) = sp.edit().putBoolean("shuffle", value).apply()

    var repeatMode: RepeatMode
        get() = RepeatMode.entries.firstOrNull { it.name == sp.getString("repeat", null) } ?: RepeatMode.OFF
        set(value) = sp.edit().putString("repeat", value.name).apply()

    var source: PlaySource?
        get() {
            val key = sp.getString("source_key", null) ?: return null
            return PlaySource(key, sp.getString("source_name", null) ?: return null)
        }
        set(value) = sp.edit().putString("source_key", value?.key).putString("source_name", value?.name).apply()

    val index: Int
        get() = sp.getInt("index", 0)

    val positionMs: Long
        get() = sp.getLong("position_ms", 0L)

    /** Whether the queue on disk counts. Cheap enough for a broadcast receiver. */
    var hasQueue: Boolean
        get() = sp.getBoolean("has_queue", false)
        set(value) = sp.edit().putBoolean("has_queue", value).apply()

    /** How long the current track was heard so far, and since when. It is one play until it changes. */
    val heardMs: Long
        get() = sp.getLong("heard_ms", 0L)

    val startedAtSec: Long
        get() = sp.getLong("started_at", 0L)

    fun savePosition(index: Int, positionMs: Long, heardMs: Long, startedAtSec: Long) {
        sp.edit()
            .putInt("index", index)
            .putLong("position_ms", positionMs)
            .putLong("heard_ms", heardMs)
            .putLong("started_at", startedAtSec)
            .apply()
    }

    /** The play so far was recorded. */
    fun clearHeard() = sp.edit().remove("heard_ms").remove("started_at").apply()

    /** Blocking file access: call off the main thread. */
    fun writeQueue(queue: PlayQueue) {
        if (queue.entries.isEmpty()) {
            file.delete()
            return
        }
        val slotByUid = queue.entries.withIndex().associate { (i, entry) -> entry.uid to i }
        val saved = SavedQueue(
            trackIds = queue.entries.map { it.track.id },
            sourceOrder = queue.sourceOrder.mapNotNull { slotByUid[it] },
            played = queue.played.mapNotNull { slotByUid[it] },
        )
        val out = file.startWrite()
        try {
            out.write(Json.encodeToString(saved).toByteArray())
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
        }
    }

    /** Blocking file access: call off the main thread. */
    fun readQueue(): SavedQueue? {
        if (!hasQueue) return null
        return runCatching {
            Json.decodeFromString<SavedQueue>(file.readFully().decodeToString())
        }.getOrNull()?.takeIf { it.trackIds.isNotEmpty() }
    }
}
