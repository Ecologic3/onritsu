package app.onritsu.android.player

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.media.MediaFormat
import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionToken
import app.onritsu.android.OnritsuApp
import app.onritsu.android.data.db.OnritsuDatabase
import app.onritsu.android.data.db.PlayEventEntity
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.widget.WidgetState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList

/** Runs the real service, session and player. Only the audio hardware is simulated. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(shadows = [ClockedAudioTrack::class])
abstract class PlayerHarness {
    protected val app = RuntimeEnvironment.getApplication() as OnritsuApp
    protected val scope = CoroutineScope(Dispatchers.Main.immediate)
    protected val errors = mutableListOf<String>()

    /** What would have crashed the app. Robolectric goes on after these. */
    private val crashes = CopyOnWriteArrayList<Throwable>()
    private val crashHandler = Thread.getDefaultUncaughtExceptionHandler()
    protected lateinit var playback: PlaybackManager
    protected lateinit var service: ServiceController<OnritsuPlaybackService>

    /** Reachable only once a controller has connected, which is what Media3 needs as well. */
    protected val player: Player?
        get() = service.get().sessions.firstOrNull()?.player

    @Before
    fun setUp() {
        Thread.setDefaultUncaughtExceptionHandler { _, e -> crashes += e }
        ShadowMediaCodecList.addCodec(rawDecoder())
        playback = app.playbackManager
        scope.launch { playback.errors.collect { errors += it } }
        startService()
    }

    @After
    fun tearDown() {
        scope.cancel()
        service.destroy()
        val instance = OnritsuDatabase::class.java.getDeclaredField("INSTANCE").apply { isAccessible = true }
        (instance.get(null) as OnritsuDatabase?)?.close()
        instance.set(null, null)
        Thread.setDefaultUncaughtExceptionHandler(crashHandler)
        crashes.firstOrNull()?.let { throw AssertionError("The app would have crashed", it) }
    }

    protected fun plays(): List<PlayEventEntity> = runBlocking { app.repository.dao.getPlaysSince(0L) }

    /** What the widgets show right now. */
    protected fun widget(): WidgetState = runBlocking { WidgetState.of(playback.state, app.repository).first() }

    protected fun assertSameOrder() {
        val player = player!!
        val ids = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
        assertEquals(playback.state.value.queue.map { it.id }, ids)
        assertEquals(playback.state.value.currentIndex, player.currentMediaItemIndex)
    }

    /** Stays at the same song for as long as a test needs. */
    protected fun playOnRepeat(tracks: List<TrackEntity>, startIndex: Int = 0, source: PlaySource? = null) {
        playback.playList(tracks, startIndex, source)
        while (playback.state.value.repeatMode != RepeatMode.ONE) playback.cycleRepeat()
    }

    protected fun connectController(): MediaController {
        val token = SessionToken(app, ComponentName(app, OnritsuPlaybackService::class.java))
        val future = MediaController.Builder(app, token).buildAsync()
        waitFor("controller") { future.isDone }
        return future.get()
    }

    protected fun restartService(whileStopped: () -> Unit = {}) {
        service.destroy()
        whileStopped()
        startService()
    }

    private fun startService() {
        service = Robolectric.buildService(OnritsuPlaybackService::class.java).create()
        val binder = service.get().onBind(Intent(MediaSessionService.SERVICE_INTERFACE))
        shadowOf(app as Application).setComponentNameAndServiceForBindService(
            ComponentName(app, OnritsuPlaybackService::class.java),
            binder,
        )
    }

    protected fun songs(vararg ids: String, seconds: Int = 30): List<TrackEntity> {
        val songs = ids.map { track(it, Uri.fromFile(wav(it, seconds)).toString(), seconds * 1_000L) }
        runBlocking { app.repository.dao.insertTracks(songs) }
        return songs
    }

    /**
     * The file has to fit into the first megabyte the player loads. The simulated speaker takes any
     * amount of audio even while paused, so a song loaded in several steps can leave the player
     * waiting for samples the speaker already has.
     */
    protected fun wav(name: String, seconds: Int): File {
        val rate = 4_000
        val bytes = rate * seconds
        check(bytes < 1_000_000) { "$seconds s are too long" }
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate).putShort(1).putShort(8)
            .put("data".toByteArray()).putInt(bytes)
        return File(app.cacheDir, "$name.wav").apply { writeBytes(header.array() + ByteArray(bytes)) }
    }

    private fun rawDecoder() = MediaCodecInfoBuilder.newBuilder()
        .setName("c2.android.raw.decoder")
        .setCapabilities(
            MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                .setMediaFormat(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_RAW, 4_000, 1))
                .build(),
        )
        .build()

    /**
     * Lets the simulated clock and the real background threads advance until [condition] holds.
     * With [clockLead] the clock runs at least that many times faster than real time.
     */
    protected fun waitFor(what: String, clockLead: Long = 0L, condition: () -> Boolean) {
        val deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos()
        var last = System.nanoTime()
        while (!condition()) {
            val now = System.nanoTime()
            check(now < deadline) { "Timed out waiting for $what, ${describe()}" }
            advance(Duration.ofNanos((now - last) * clockLead).toMillis().coerceAtLeast(20L))
            last = now
        }
    }

    private fun describe(): String {
        val state = playback.state.value
        val own = "app: track ${state.currentTrack?.id}, playing ${state.isPlaying}, buffering ${state.isBuffering}, errors $errors"
        val player = player ?: return own
        return "$own; player: ${player.mediaItemCount} songs, state ${player.playbackState}, " +
            "playWhenReady ${player.playWhenReady}, held back ${player.playbackSuppressionReason}, " +
            "at ${player.currentPosition}, error ${player.playerError?.errorCodeName}"
    }

    protected fun advance(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        Thread.sleep(1)
    }
}
