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
import androidx.media3.session.MediaLibraryService
import androidx.media3.session.SessionToken
import app.onritsu.android.OnritsuApp
import app.onritsu.android.data.db.OnritsuDatabase
import app.onritsu.android.data.db.PlayEventEntity
import app.onritsu.android.data.db.TrackEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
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
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration

/** Runs the real service, session and player. Only the audio hardware is simulated. */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
abstract class PlayerHarness {
    protected val app = RuntimeEnvironment.getApplication() as OnritsuApp
    protected val scope = CoroutineScope(Dispatchers.Main.immediate)
    protected val errors = mutableListOf<String>()
    protected lateinit var playback: PlaybackManager
    protected lateinit var service: ServiceController<OnritsuPlaybackService>

    /** Reachable only once a controller has connected, which is what Media3 needs as well. */
    protected val player: Player?
        get() = service.get().sessions.firstOrNull()?.player

    @Before
    fun setUp() {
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
    }

    protected fun plays(): List<PlayEventEntity> = runBlocking { app.repository.dao.getPlaysSince(0L) }

    protected fun assertSameOrder() {
        val player = player!!
        val ids = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId }
        assertEquals(playback.state.value.queue.map { it.id }, ids)
        assertEquals(playback.state.value.currentIndex, player.currentMediaItemIndex)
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
        val binder = service.get().onBind(Intent(MediaLibraryService.SERVICE_INTERFACE))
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

    protected fun wav(name: String, seconds: Int): File {
        val rate = 8_000
        val bytes = rate * seconds * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVEfmt ".toByteArray())
            .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(bytes)
        return File(app.cacheDir, "$name.wav").apply { writeBytes(header.array() + ByteArray(bytes)) }
    }

    private fun rawDecoder() = MediaCodecInfoBuilder.newBuilder()
        .setName("c2.android.raw.decoder")
        .setCapabilities(
            MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                .setMediaFormat(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_RAW, 8_000, 1))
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
            check(now < deadline) { "Timed out waiting for $what" }
            advance(Duration.ofNanos((now - last) * clockLead).toMillis().coerceAtLeast(20L))
            last = now
        }
    }

    protected fun advance(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))
        Thread.sleep(1)
    }
}
