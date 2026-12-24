package app.onritsu.android.player

import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import app.onritsu.android.data.db.TrackEntity
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodec
import org.robolectric.shadows.ShadowMediaCodecList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Plays WebM/Opus from a server that behaves like Onritsu's while it is still encoding. */
@OptIn(UnstableApi::class)
class LiveTranscodeTest : PlayerHarness() {
    private val server = MockWebServer()
    private val encoded = CountDownLatch(1)
    private val probes = AtomicInteger()
    private var wholeFile = "finished"
    private val positions = mutableListOf<Long>()

    @Before
    fun startServer() {
        ShadowMediaCodecList.addCodec(
            MediaCodecInfoBuilder.newBuilder()
                .setName(OPUS)
                .setCapabilities(
                    MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
                        .setMediaFormat(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48_000, 1))
                        .build(),
                )
                .build(),
        )
        // 20 ms of silence for every packet.
        ShadowMediaCodec.addDecoder(
            OPUS,
            ShadowMediaCodec.CodecConfig(4_096, 4_096) { _, out -> out.put(ByteArray(1_920)) },
        )
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = when {
                request.path.orEmpty().contains("/stream?quality=") -> stream(request.getHeader("Range"))
                else -> MockResponse().setResponseCode(404)
            }
        }
        server.start()
        app.repository.prefs.serverUrl = server.url("/").toString()
        app.repository.prefs.bearerToken = "token"
        app.repository.prefs.streamQuality = "low"
        assertTrue(app.repository.api.isConfigured())
    }

    @After
    fun stopServer() {
        encoded.countDown()
        server.shutdown()
    }

    @Test
    fun seekingWaitsForTheEncoderWhileTheMusicPlaysOn() {
        playback.playList(remote("a", "b"))
        waitFor("playback") { player?.isPlaying == true && player!!.currentPosition > 500L }
        assertFalse(player!!.isCurrentMediaItemSeekable)

        playback.seekTo(25_000L)
        playback.seekTo(20_000L)
        waitFor("the question to the server") { probes.get() > 0 }
        assertEquals(20_000L, playback.position.value.positionMs)
        assertTrue(player!!.isPlaying)
        assertTrue(player!!.currentPosition in 500L..19_000L)

        encoded.countDown()
        waitFor("the seek") { player!!.isCurrentMediaItemSeekable && player!!.isPlaying }
        assertTrue("at ${player!!.currentPosition}", player!!.currentPosition >= 20_000L)
        assertEquals("a", player!!.currentMediaItem?.mediaId)
        assertEquals(2, player!!.mediaItemCount)
        assertEquals(1, probes.get())
        assertEquals(emptyList<String>(), errors)
    }

    @Test
    fun aNewQualityIsUsedAtOnceAndKeepsThePosition() {
        fun qualities() = (0 until player!!.mediaItemCount).map { player!!.getMediaItemAt(it).localConfiguration!!.uri.getQueryParameter("quality") }
        playback.playList(remote("a", "b"))
        waitFor("playback") { player?.isPlaying == true && player!!.currentPosition > 500L }

        app.repository.prefs.streamQuality = "high"
        playback.onStreamQualityChanged()
        waitFor("the question to the server") { probes.get() > 0 }
        assertEquals(listOf("low", "high"), qualities())
        assertTrue(player!!.isPlaying)

        val before = player!!.currentPosition
        encoded.countDown()
        waitFor("the new stream") { qualities() == listOf("high", "high") && player!!.isPlaying }
        assertTrue("at ${player!!.currentPosition}", player!!.currentPosition >= before)
        assertEquals("a", player!!.currentMediaItem?.mediaId)
        assertEquals(emptyList<String>(), errors)
    }

    @Test
    fun aFileThatNeverSeeksIsLoadedAgainOnlyOnce() {
        wholeFile = "growing"
        encoded.countDown()
        playback.playList(remote("a", "b"))
        waitFor("playback") { player?.isPlaying == true }
        assertFalse(player!!.isCurrentMediaItemSeekable)
        playback.seekTo(20_000L)
        waitFor("the question to the server") { probes.get() > 0 }
        waitFor("playback from the start") { player!!.isPlaying && playback.position.value.positionMs < 10_000L }
        playback.seekTo(20_000L)
        advance(200L)
        assertEquals(1, probes.get())
    }

    @Test
    fun aPendingSeekIsDroppedWithItsTrack() {
        playback.playList(remote("a", "b"))
        waitFor("playback") { player?.isPlaying == true }
        playback.seekTo(20_000L)
        waitFor("the question to the server") { probes.get() > 0 }
        playback.next()
        assertEquals("b", playback.state.value.currentTrack?.id)
        assertEquals(0L, playback.position.value.positionMs)
        encoded.countDown()
        advance(200L)
        assertTrue("at ${player!!.currentPosition}", player!!.currentPosition < 20_000L)
    }

    @Test
    fun startingInTheMiddleWaitsForTheEncoder() {
        startAt12Seconds()
        waitFor("the question to the server") { probes.get() > 0 }
        // Android allows this only shortly after the tap that started it.
        assertNotNull(shadowOf(service.get()).lastForegroundNotification)
        encoded.countDown()
        waitFor("playback") { positions.addIfPlaying() }
        assertTrue("started at $positions", positions.first() >= 12_000L)
    }

    @Test
    fun aSlowEncoderDoesNotRestartTheTrackSilently() {
        startAt12Seconds()
        waitFor("playback from the start") { player?.isPlaying == true }
        assertFalse(player!!.isCurrentMediaItemSeekable)
        assertEquals(12_000L, playback.position.value.positionMs)
        encoded.countDown()
        // The position alone would not do, the unseekable stream gets there by playing.
        waitFor("the saved position") {
            player!!.isPlaying && player!!.isCurrentMediaItemSeekable && player!!.currentPosition >= 12_000L
        }
        assertEquals("a", playback.state.value.currentTrack?.id)
    }

    /** Like Play after the app was killed at 0:12. */
    private fun startAt12Seconds() {
        playback.playList(remote("a", "b"))
        playback.togglePlayPause()
        waitFor("a loaded queue") { player?.mediaItemCount == 2 }
        restartService { playback.seekTo(12_000L) }
        playback.togglePlayPause()
    }

    private fun MutableList<Long>.addIfPlaying(): Boolean =
        player?.isPlaying == true && add(player!!.currentPosition)

    private fun stream(range: String?): MockResponse {
        if (range == "bytes=0-0") {
            probes.incrementAndGet()
            encoded.await(20, TimeUnit.SECONDS)
        }
        if (encoded.count > 0L) {
            return MockResponse().setHeader("Accept-Ranges", "none").setHeader("Content-Type", "audio/webm")
                .setChunkedBody(Buffer().write(bytes("growing")), 1_024)
        }
        val file = bytes(wholeFile)
        val asked = range?.removePrefix("bytes=")?.split("-")
        val from = asked?.get(0)?.toInt() ?: 0
        val to = asked?.get(1)?.toIntOrNull() ?: file.lastIndex
        return MockResponse()
            .setResponseCode(if (asked == null) 200 else 206)
            .setHeader("Accept-Ranges", "bytes")
            .setHeader("Content-Type", "audio/webm")
            .setHeader("Content-Range", "bytes $from-$to/${file.size}")
            .setBody(Buffer().write(file, from, to - from + 1))
    }

    private fun bytes(name: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream("audio/$name.webm")!!.use { it.readBytes() }

    private fun remote(vararg ids: String): List<TrackEntity> {
        val tracks = ids.map { track(it, durationMs = 30_000L).copy(source = "remote", remoteId = it) }
        runBlocking { app.repository.dao.insertTracks(tracks) }
        return tracks
    }

    private companion object {
        const val OPUS = "c2.android.opus.decoder"
    }
}
