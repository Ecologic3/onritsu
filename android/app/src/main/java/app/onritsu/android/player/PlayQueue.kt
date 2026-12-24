package app.onritsu.android.player

import app.onritsu.android.data.db.TrackEntity
import kotlin.random.Random

/** One queue slot. The same track can be queued twice, so every slot has its own [uid]. */
data class QueueEntry(val uid: Long, val track: TrackEntity)

/**
 * The play queue. [entries] is always the real play order: shuffling reorders it, so the visible
 * queue, "Play next" and moves work the same with shuffle on or off.
 *
 * [sourceOrder] holds the unshuffled order as uids while shuffle is on, and is empty otherwise.
 * [played] holds the uids heard before the current track in this round, in the order they were heard.
 */
data class PlayQueue(
    val entries: List<QueueEntry> = emptyList(),
    val currentIndex: Int = -1,
    val shuffle: Boolean = false,
    val sourceOrder: List<Long> = emptyList(),
    val played: List<Long> = emptyList(),
) {
    val current: QueueEntry?
        get() = entries.getOrNull(currentIndex)

    /** Moves on to another slot, or back to the one before. */
    fun withCurrent(index: Int): PlayQueue {
        if (index !in entries.indices || index == currentIndex) return this
        val heard = if (index == currentIndex - 1) played else markPlayed()
        return copy(currentIndex = index, played = heard - entries[index].uid)
    }

    private fun markPlayed(): List<Long> = current?.let { played - it.uid + it.uid } ?: played

    /** Plays the slot at [index] now. While shuffled the ones in between stay to come. */
    fun jumpTo(index: Int): PlayQueue {
        val picked = entries.getOrNull(index)
        if (picked == null || index == currentIndex) return this
        val heard = markPlayed() - picked.uid
        if (!shuffle || current == null) return copy(currentIndex = index, played = heard)
        val to = if (index < currentIndex) currentIndex else currentIndex + 1
        return move(index, to).copy(currentIndex = to, played = heard)
    }

    /**
     * On the last track of a shuffled round: puts a random track in front, where the next round
     * starts. It has to be known this early for a change without a gap.
     */
    fun withNextRoundPlanned(random: Random = Random.Default): PlayQueue {
        if (!shuffle || entries.size < 3 || currentIndex != entries.lastIndex) return this
        // Taking the track before the current one would change where Previous goes.
        val choices = if (entries.size > 3) entries.size - 2 else entries.size - 1
        return move(random.nextInt(choices), 0)
    }

    /** Starts over with the first track. With [reshuffle] the others follow in a new random order. */
    fun newRound(reshuffle: Boolean, random: Random = Random.Default): PlayQueue {
        if (entries.isEmpty()) return this
        val others = entries.drop(1)
        return copy(
            entries = if (reshuffle && shuffle) entries.take(1) + others.shuffled(random) else entries,
            currentIndex = 0,
            played = emptyList(),
        )
    }

    /** Shuffling keeps what was heard, then the current track, and puts the rest in random order. */
    fun withShuffle(enabled: Boolean, random: Random = Random.Default): PlayQueue {
        if (enabled == shuffle) return this
        val playing = current ?: return copy(shuffle = enabled)
        if (enabled) {
            val byUid = entries.associateBy { it.uid }
            val past = played.filter { it != playing.uid }.mapNotNull { byUid[it] }
            val rest = entries - past.toSet() - playing
            return copy(
                entries = past + playing + rest.shuffled(random),
                currentIndex = past.size,
                shuffle = true,
                sourceOrder = entries.map { it.uid },
            )
        }
        val rank = sourceOrder.withIndex().associate { (i, uid) -> uid to i }
        val restored = entries.sortedBy { rank[it.uid] ?: Int.MAX_VALUE }
        return copy(
            entries = restored,
            currentIndex = restored.indexOfFirst { it.uid == playing.uid },
            shuffle = false,
            sourceOrder = emptyList(),
        )
    }

    fun append(tracks: List<TrackEntity>): PlayQueue {
        val added = newEntries(tracks)
        return copy(
            entries = entries + added,
            currentIndex = if (entries.isEmpty() && added.isEmpty()) currentIndex else currentIndex.coerceAtLeast(0),
            sourceOrder = if (shuffle) sourceOrder + added.map { it.uid } else sourceOrder,
        )
    }

    fun insertNext(tracks: List<TrackEntity>): PlayQueue {
        val playing = current ?: return append(tracks)
        val added = newEntries(tracks)
        return copy(
            entries = entries.toMutableList().apply { addAll(currentIndex + 1, added) },
            sourceOrder = if (shuffle) {
                sourceOrder.toMutableList().apply { addAll(indexOf(playing.uid) + 1, added.map { it.uid }) }
            } else {
                sourceOrder
            },
        )
    }

    fun move(from: Int, to: Int): PlayQueue {
        if (from == to || from !in entries.indices || to !in entries.indices) return this
        return copy(
            entries = entries.toMutableList().apply { add(to, removeAt(from)) },
            currentIndex = when (currentIndex) {
                from -> to
                in (from + 1)..to -> currentIndex - 1
                in to until from -> currentIndex + 1
                else -> currentIndex
            },
        )
    }

    /** Removing the current track makes the next one current, or the first when it was the last. */
    fun remove(index: Int): PlayQueue {
        if (index !in entries.indices) return this
        val uid = entries[index].uid
        val left = entries.toMutableList().apply { removeAt(index) }
        return copy(
            entries = left,
            currentIndex = when {
                left.isEmpty() -> -1
                index < currentIndex -> currentIndex - 1
                currentIndex > left.lastIndex -> 0
                else -> currentIndex
            },
            sourceOrder = sourceOrder.filter { it != uid },
            played = played.filter { it != uid },
        )
    }

    /**
     * Drops every slot not in [uids]. A dropped current track is replaced by the nearest one left
     * after it, or before it when there is none.
     */
    fun retain(uids: Set<Long>): PlayQueue {
        if (entries.all { it.uid in uids }) return this
        val left = entries.filter { it.uid in uids }
        val playing = (currentIndex.coerceAtLeast(0)..entries.lastIndex).firstOrNull { entries[it].uid in uids }
            ?: (currentIndex - 1 downTo 0).firstOrNull { entries[it].uid in uids }
        return copy(
            entries = left,
            currentIndex = if (playing == null) -1 else left.indexOfFirst { it.uid == entries[playing].uid },
            sourceOrder = sourceOrder.filter { it in uids },
            played = played.filter { it in uids },
        )
    }

    fun withTrack(uid: Long, track: TrackEntity): PlayQueue =
        copy(entries = entries.map { if (it.uid == uid) it.copy(track = track) else it })

    fun withTracks(change: (TrackEntity) -> TrackEntity): PlayQueue =
        copy(entries = entries.map { it.copy(track = change(it.track)) })

    /** Index after the current one, wrapping to the first with [wrap], or null at the end. */
    fun nextIndex(wrap: Boolean): Int? = when {
        currentIndex < entries.lastIndex -> currentIndex + 1
        wrap && entries.isNotEmpty() -> 0
        else -> null
    }

    fun previousIndex(wrap: Boolean): Int? = when {
        currentIndex > 0 -> currentIndex - 1
        wrap && entries.isNotEmpty() -> entries.lastIndex
        else -> null
    }

    private fun newEntries(tracks: List<TrackEntity>): List<QueueEntry> {
        val first = (entries.maxOfOrNull { it.uid } ?: -1L) + 1L
        return tracks.mapIndexed { i, track -> QueueEntry(first + i, track) }
    }

    companion object {
        /**
         * Rebuilds a saved queue. [slots] holds null for tracks that no longer exist, [index],
         * [sourceOrder] and [played] count in slots.
         */
        fun restore(
            slots: List<TrackEntity?>,
            index: Int,
            sourceOrder: List<Int>,
            played: List<Int> = emptyList(),
        ): PlayQueue {
            val entries = slots.mapIndexedNotNull { i, track -> track?.let { QueueEntry(i.toLong(), it) } }
            if (entries.isEmpty()) return PlayQueue(shuffle = sourceOrder.isNotEmpty())
            val uids = entries.mapTo(HashSet()) { it.uid }
            return PlayQueue(
                entries = entries,
                currentIndex = entries.indexOfFirst { it.uid >= index }.takeIf { it >= 0 } ?: entries.lastIndex,
                shuffle = sourceOrder.isNotEmpty(),
                sourceOrder = sourceOrder.map { it.toLong() }.filter { it in uids },
                played = played.map { it.toLong() }.filter { it in uids },
            )
        }

        fun of(
            tracks: List<TrackEntity>,
            startIndex: Int = 0,
            shuffle: Boolean = false,
            random: Random = Random.Default,
        ): PlayQueue {
            if (tracks.isEmpty()) return PlayQueue(shuffle = shuffle)
            return PlayQueue(
                entries = tracks.mapIndexed { i, track -> QueueEntry(i.toLong(), track) },
                currentIndex = startIndex.coerceIn(0, tracks.lastIndex),
            ).withShuffle(shuffle, random)
        }
    }
}
