package app.onritsu.android.player

import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val MUSIC = AudioAttributes.Builder()
    .setUsage(C.USAGE_MEDIA)
    .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
    .build()

/** Only one player can hold the audio focus. It is also the one that stops when headphones are pulled out. */
@OptIn(UnstableApi::class)
internal fun ExoPlayer.setInCharge(inCharge: Boolean) {
    setAudioAttributes(MUSIC, inCharge)
    setHandleAudioBecomingNoisy(inCharge)
}

/**
 * Fades a song out while the next one already plays, each in a player of its own. The web app does
 * the same with its two decks.
 */
@OptIn(UnstableApi::class)
internal class Crossfade(
    private val scope: CoroutineScope,
    private val newPlayer: () -> ExoPlayer,
    private val onLevelChanged: () -> Unit,
) {
    /** Waits with the next song, or for the next crossfade. */
    private var standby: ExoPlayer? = null
    private var leaving: ExoPlayer? = null
    private var leavingVolume = 1f
    private var totalMs = 1L
    private var leftMs = 0L
    private var job: Job? = null

    val isRunning: Boolean
        get() = leaving != null

    /** How far the song that comes in is, from 0 to 1. */
    val level: Float
        get() = if (isRunning) 1f - leftMs.toFloat() / totalMs else 1f

    val isPrepared: Boolean
        get() = standby?.playbackState == Player.STATE_READY

    fun prepare(item: MediaItem) {
        val player = standby ?: newPlayer().also { standby = it }
        if (player.currentMediaItem == item) return
        player.playWhenReady = false
        player.setMediaItem(item)
        player.prepare()
    }

    /** Hands the queue of [from] to the prepared player and returns it. [from] goes on until [run] has faded it out. */
    fun start(from: ExoPlayer, ms: Long): ExoPlayer {
        val to = checkNotNull(standby)
        val items = List(from.mediaItemCount, from::getMediaItemAt)
        val index = from.nextMediaItemIndex
        to.addMediaItems(items.subList(index + 1, items.size))
        to.addMediaItems(0, items.subList(0, index))
        from.setInCharge(false)
        to.setInCharge(true)
        standby = null
        leaving = from
        leavingVolume = from.volume
        totalMs = ms
        leftMs = ms
        return to
    }

    /** Both songs stop and go on together. */
    fun run(isPlaying: Boolean) {
        val player = leaving ?: return
        player.playWhenReady = isPlaying
        if (!isPlaying) {
            job?.cancel()
            return
        }
        if (job?.isActive == true) return
        job = scope.launch {
            var last = SystemClock.elapsedRealtime()
            while (leftMs > 0L) {
                delay(TICK_MS)
                val now = SystemClock.elapsedRealtime()
                leftMs = (leftMs - (now - last)).coerceAtLeast(0L)
                last = now
                player.volume = leavingVolume * (1f - level)
                onLevelChanged()
            }
            end()
        }
    }

    /** Only the current song is left. */
    fun end() {
        val player = leaving ?: return
        leaving = null
        standby = player.apply { empty() }
        onLevelChanged()
        job?.cancel()
    }

    /** Also forgets the next song. */
    fun reset() {
        end()
        standby?.empty()
    }

    fun release() {
        reset()
        standby?.release()
        standby = null
    }

    private fun ExoPlayer.empty() {
        playWhenReady = false
        stop()
        clearMediaItems()
    }

    private companion object {
        const val TICK_MS = 40L
    }
}
