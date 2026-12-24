package app.onritsu.android.player

/** Measures how long the current track was really heard, without polling. */
class ListenClock(private val nowMs: () -> Long) {
    private var bankedMs = 0L
    private var runningSinceMs: Long? = null

    val heardMs: Long
        get() = bankedMs + (runningSinceMs?.let { nowMs() - it } ?: 0L)

    /** Goes on from what was heard before the app was closed. */
    fun resumeFrom(heardMs: Long) {
        bankedMs = heardMs
    }

    fun start() {
        if (runningSinceMs == null) runningSinceMs = nowMs()
    }

    fun pause() {
        bankedMs = heardMs
        runningSinceMs = null
    }

    /** Returns the time heard so far and starts over for the next track, keeping the run state. */
    fun take(): Long {
        val heard = heardMs
        bankedMs = 0L
        if (runningSinceMs != null) runningSinceMs = nowMs()
        return heard
    }
}
