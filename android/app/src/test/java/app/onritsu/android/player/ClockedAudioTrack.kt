package app.onritsu.android.player

import android.media.AudioTrack
import android.os.SystemClock
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.RealObject
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowAudioTrack

/**
 * Robolectric's speaker has played everything it was given at once, so the speed of the machine
 * decides when a song ends. This one takes as long as the simulated clock says.
 */
@Implements(AudioTrack::class)
class ClockedAudioTrack : ShadowAudioTrack() {
    @RealObject
    private lateinit var track: AudioTrack
    private var playedMs = 0L
    private var startedAt: Long? = null

    private fun elapsedMs() = playedMs + (startedAt?.let { SystemClock.elapsedRealtime() - it } ?: 0L)

    @Implementation
    @Synchronized
    override fun play() {
        super.play()
        if (startedAt == null) startedAt = SystemClock.elapsedRealtime()
    }

    @Implementation
    @Synchronized
    fun pause() {
        Shadow.directlyOn<Unit, AudioTrack>(track, AudioTrack::class.java, "pause")
        playedMs = elapsedMs()
        startedAt = null
    }

    @Implementation
    @Synchronized
    override fun flush() {
        super.flush()
        playedMs = 0L
        startedAt = startedAt?.let { SystemClock.elapsedRealtime() }
    }

    @Implementation
    @Synchronized
    override fun getPlaybackHeadPosition(): Int =
        (elapsedMs() * track.sampleRate / 1_000L).coerceAtMost(super.getPlaybackHeadPosition().toLong()).toInt()
}
