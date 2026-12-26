package app.onritsu.android.player

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackRecoveryTest {
    private val recovery = PlaybackRecovery()

    private fun fail(
        failure: PlaybackFailure,
        playedMs: Long = 0L,
        hasNext: Boolean = true,
        queueSize: Int = 100,
    ) = recovery.onFailure(failure, playedMs, hasNext, queueSize)

    @Test
    fun aQueueOfBrokenTracksStops() {
        val steps = generateSequence { fail(PlaybackFailure.TRACK) }.takeWhile { it != RecoveryStep.Stop }.take(50).toList()
        assertEquals(List(PlaybackRecovery.MAX_SKIPS_IN_A_ROW) { RecoveryStep.Skip }, steps)
    }

    @Test
    fun repeatAllDoesNotCycleAShortBrokenQueue() {
        assertEquals(RecoveryStep.Skip, fail(PlaybackFailure.TRACK, queueSize = 2))
        assertEquals(RecoveryStep.Stop, fail(PlaybackFailure.TRACK, queueSize = 2))
    }

    @Test
    fun aLostNetworkIsRetriedAndNeverSkips() {
        PlaybackRecovery.NETWORK_RETRY_DELAYS_MS.forEach {
            assertEquals(RecoveryStep.Retry(it), fail(PlaybackFailure.NETWORK))
        }
        assertEquals(RecoveryStep.Stop, fail(PlaybackFailure.NETWORK))
        assertEquals(283, PlaybackRecovery.NETWORK_RETRY_DELAYS_MS.sum() / 1_000)
    }

    @Test
    fun oneOutageGivesOneMessage() {
        fail(PlaybackFailure.NETWORK)
        assertTrue(recovery.isFirstFailure)
        fail(PlaybackFailure.NETWORK)
        assertFalse(recovery.isFirstFailure)
    }

    @Test
    fun realPlaybackInBetweenStartsOver() {
        repeat(3) { fail(PlaybackFailure.NETWORK) }
        val step = fail(PlaybackFailure.NETWORK, playedMs = PlaybackRecovery.HEALTHY_PLAYBACK_MS)
        assertEquals(RecoveryStep.Retry(PlaybackRecovery.NETWORK_RETRY_DELAYS_MS.first()), step)
        assertTrue(recovery.isFirstFailure)
    }

    @Test
    fun anExpiredSessionStopsAtOnce() {
        assertEquals(RecoveryStep.Stop, fail(PlaybackFailure.SIGNED_OUT))
        assertEquals(RecoveryStep.Stop, fail(PlaybackFailure.CERTIFICATE))
    }

    @Test
    fun aFailingServerIsRetriedOnceThenSkipped() {
        assertEquals(RecoveryStep.Retry(1_000L), fail(PlaybackFailure.SERVER))
        assertEquals(RecoveryStep.Skip, fail(PlaybackFailure.SERVER))
    }

    @Test
    fun failuresAreClassified() {
        fun of(code: Int, http: Int? = null, certificate: Boolean = false) = PlaybackFailure.of(code, http, certificate)
        val offline = PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED
        val badStatus = PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
        assertEquals(PlaybackFailure.NETWORK, of(offline))
        assertEquals(PlaybackFailure.CERTIFICATE, of(offline, certificate = true))
        assertEquals(PlaybackFailure.SIGNED_OUT, of(badStatus, 401))
        assertEquals(PlaybackFailure.TRACK, of(badStatus, 404))
        assertEquals(PlaybackFailure.SERVER, of(badStatus, 503))
        for (proxy in listOf(502, 504, 523, 530)) assertEquals(PlaybackFailure.NETWORK, of(badStatus, proxy))
        assertEquals(PlaybackFailure.TRACK, of(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        assertEquals(PlaybackFailure.TRACK, of(PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED))
        assertEquals(PlaybackFailure.DEVICE, of(PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED))
    }
}
