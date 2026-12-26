package app.onritsu.android.player

import androidx.media3.common.PlaybackException

enum class PlaybackFailure {
    /** The server cannot be reached. */
    NETWORK,

    /** The server answered with a temporary error. */
    SERVER,
    SIGNED_OUT,
    CERTIFICATE,

    /** This one track is missing or cannot be decoded. */
    TRACK,

    /** The phone's audio output or decoder failed. */
    DEVICE,
    ;

    companion object {
        fun of(errorCode: Int, httpStatus: Int?, certificateRejected: Boolean): PlaybackFailure = when {
            certificateRejected -> CERTIFICATE
            httpStatus == 401 -> SIGNED_OUT
            // A proxy in front of the server that gets no answer from it. 520 to 530 are Cloudflare's.
            httpStatus == 502 || httpStatus == 504 || httpStatus in 520..530 -> NETWORK
            httpStatus == 408 || httpStatus == 429 || (httpStatus != null && httpStatus >= 500) -> SERVER
            httpStatus != null -> TRACK
            else -> when (errorCode) {
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                -> NETWORK
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED,
                PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
                PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
                PlaybackException.ERROR_CODE_TIMEOUT,
                PlaybackException.ERROR_CODE_FAILED_RUNTIME_CHECK,
                PlaybackException.ERROR_CODE_UNSPECIFIED,
                -> DEVICE
                else -> TRACK
            }
        }
    }
}

sealed interface RecoveryStep {
    data class Retry(val delayMs: Long) : RecoveryStep
    data object Skip : RecoveryStep
    data object Stop : RecoveryStep
}

/**
 * Decides what happens after a playback failure. Every path ends: retries per track are limited,
 * and so are skips in a row without any real playback in between.
 */
class PlaybackRecovery {
    private var retries = 0
    private var skips = 0

    /** True until the first failure since playback last worked, so one outage gives one message. */
    var isFirstFailure = true
        private set

    fun reset() {
        retries = 0
        skips = 0
        isFirstFailure = true
    }

    /** [playedMs] is the real playback time since the previous failure. */
    fun onFailure(failure: PlaybackFailure, playedMs: Long, hasNext: Boolean, queueSize: Int): RecoveryStep {
        if (playedMs >= HEALTHY_PLAYBACK_MS) reset()
        val delays = when (failure) {
            PlaybackFailure.NETWORK -> NETWORK_RETRY_DELAYS_MS
            PlaybackFailure.SERVER, PlaybackFailure.DEVICE -> SHORT_RETRY_DELAYS_MS
            else -> emptyList()
        }
        isFirstFailure = retries == 0 && skips == 0
        delays.getOrNull(retries)?.let {
            retries++
            return RecoveryStep.Retry(it)
        }
        retries = 0
        val canSkip = when (failure) {
            // These hit every other track from the server too.
            PlaybackFailure.NETWORK, PlaybackFailure.SIGNED_OUT, PlaybackFailure.CERTIFICATE -> false
            else -> hasNext && skips < minOf(queueSize - 1, MAX_SKIPS_IN_A_ROW)
        }
        if (!canSkip) {
            skips = 0
            return RecoveryStep.Stop
        }
        skips++
        return RecoveryStep.Skip
    }

    companion object {
        const val MAX_SKIPS_IN_A_ROW = 5
        const val HEALTHY_PLAYBACK_MS = 10_000L
        /** About five minutes: a tunnel, or a server that restarts for an update. */
        val NETWORK_RETRY_DELAYS_MS = listOf(3_000L, 10_000L) + List(9) { 30_000L }
        val SHORT_RETRY_DELAYS_MS = listOf(1_000L)
    }
}
