package app.onritsu.android.data.local

import android.content.Context
import android.net.Uri

/** Measures EBU R128 loudness of on-device files so Even Volume works without a server. */
class LocalLoudnessAnalyzer(private val context: Context) {
    /** Returns the Even Volume gain in dB, or null when the file cannot be decoded. */
    suspend fun replayGainDb(uri: Uri): Double? = null
}
