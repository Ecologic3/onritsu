package app.onritsu.android.data.local

import android.content.Context
import java.io.File

/** Waveforms of files on this phone, one small file each. Blocking: call off the main thread. */
class LocalWaveforms(context: Context) {
    private val dir = File(context.filesDir, "local_waveforms").apply { mkdirs() }

    /** Files of another size are from versions that drew the size of the packets. */
    fun has(trackId: String): Boolean = file(trackId).length() == WaveformMeter.BUCKETS.toLong()

    fun read(trackId: String): List<Float>? {
        if (!has(trackId)) return null
        return runCatching { toPeaks(file(trackId).readBytes()) }.getOrNull()
    }

    fun write(trackId: String, waveform: ByteArray) {
        runCatching { file(trackId).writeBytes(waveform) }
    }

    /** Drops the waveform of a file whose content changed. */
    fun forget(trackId: String) {
        file(trackId).delete()
    }

    private fun file(trackId: String) = File(dir, "${trackId.replace(Regex("[^a-zA-Z0-9_-]"), "_")}.bin")

    companion object {
        fun toPeaks(waveform: ByteArray): List<Float> = waveform.map { (it.toInt() and 0xFF) / 255f }
    }
}
