package app.onritsu.android.data.local

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer

/**
 * Generates fast, cached 96-bucket audio energy waveforms on-device for local/offline tracks
 * using Android's platform [MediaExtractor], avoiding expensive full PCM decode while giving
 * local tracks responsive visual seek bars.
 */
class LocalWaveformGenerator(private val context: Context) {
    private val cacheDir = File(context.filesDir, "local_waveforms").apply { mkdirs() }

    suspend fun getOrCompute(trackId: String, uri: Uri, durationMsHint: Long): List<Float>? =
        withContext(Dispatchers.IO) {
            val cacheFile = cacheFile(trackId)
            if (cacheFile.isFile && cacheFile.length() == BUCKETS.toLong()) {
                val bytes = runCatching { cacheFile.readBytes() }.getOrNull()
                if (bytes != null && bytes.size == BUCKETS) {
                    return@withContext bytes.map { (it.toInt() and 0xFF) / 255f }
                }
            }

            val computed = runCatching { extractEnvelope(uri, durationMsHint) }.getOrNull()
                ?: return@withContext null

            runCatching {
                val packed = ByteArray(computed.size) { idx ->
                    (computed[idx].coerceIn(0f, 1f) * 255f).toInt().coerceIn(1, 255).toByte()
                }
                cacheFile.writeBytes(packed)
            }
            computed
        }

    /** Drops the cached waveform of a file whose content changed. */
    fun forget(trackId: String) {
        cacheFile(trackId).delete()
    }

    private fun cacheFile(trackId: String) =
        File(cacheDir, "${trackId.replace(Regex("[^a-zA-Z0-9_-]"), "_")}.bin")

    /** Size of the current packet, or -1 at the end. Android 8 only tells it when the packet is read. */
    private fun MediaExtractor.packetSize(buffer: ByteBuffer?): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            sampleSize
        } else {
            readSampleData(buffer!!.apply { window(0, capacity()) }, 0).toLong()
        }

    private fun extractEnvelope(uri: Uri, durationMsHint: Long): List<Float>? {
        val extractor = MediaExtractor()
        return try {
            if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                extractor.setDataSource(uri.path!!)
            } else {
                extractor.setDataSource(context, uri, null)
            }

            var audioTrack = -1
            var maxPacket = MIN_PACKET_BUFFER
            var durationUs = durationMsHint * 1000L
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrack = i
                    if (fmt.containsKey(MediaFormat.KEY_DURATION)) {
                        durationUs = fmt.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(durationUs)
                    }
                    if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        maxPacket = fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE).coerceAtLeast(maxPacket)
                    }
                    break
                }
            }
            if (audioTrack < 0) return null
            extractor.selectTrack(audioTrack)
            val packetBuffer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                null
            } else {
                ByteBuffer.allocateDirect(maxPacket)
            }

            val bucketEnergy = DoubleArray(BUCKETS)
            val bucketCounts = IntArray(BUCKETS)
            var fallbackSamples = 0
            val fallbackRaw = ArrayList<Double>(512)

            var steps = 0
            while (steps < MAX_PACKETS) {
                val sampleSize = extractor.packetSize(packetBuffer)
                if (sampleSize < 0) break
                val timeUs = extractor.sampleTime
                val energy = sampleSize.toDouble().coerceAtLeast(1.0)
                if (durationUs > 0L && timeUs >= 0L) {
                    val idx = ((timeUs * BUCKETS) / durationUs).toInt().coerceIn(0, BUCKETS - 1)
                    bucketEnergy[idx] += energy
                    bucketCounts[idx] += 1
                } else {
                    fallbackRaw += energy
                    fallbackSamples++
                }
                steps++
                if (!extractor.advance()) break
            }

            if (durationUs > 0L && bucketCounts.any { it > 0 }) {
                val avg = DoubleArray(BUCKETS) { i ->
                    if (bucketCounts[i] > 0) bucketEnergy[i] / bucketCounts[i] else 0.0
                }
                normalizeEnvelope(avg)
            } else if (fallbackSamples > 0) {
                val avg = DoubleArray(BUCKETS)
                for (b in 0 until BUCKETS) {
                    val start = (b * fallbackSamples) / BUCKETS
                    val end = (((b + 1) * fallbackSamples) / BUCKETS).coerceAtLeast(start + 1).coerceAtMost(fallbackSamples)
                    var sum = 0.0
                    for (j in start until end) sum += fallbackRaw[j]
                    avg[b] = sum / (end - start).coerceAtLeast(1)
                }
                normalizeEnvelope(avg)
            } else {
                null
            }
        } finally {
            runCatching { extractor.release() }
        }
    }

    companion object {
        const val BUCKETS = 96
        private const val MAX_PACKETS = 60_000
        private const val MIN_PACKET_BUFFER = 256 * 1024

        fun normalizeEnvelope(raw: DoubleArray): List<Float> {
            if (raw.isEmpty()) return List(BUCKETS) { 0.25f }
            val sorted = raw.sortedArray()
            val lo = sorted[(sorted.size * 0.08).toInt().coerceIn(0, sorted.lastIndex)]
            val hi = sorted[(sorted.size * 0.96).toInt().coerceIn(0, sorted.lastIndex)]
            val span = (hi - lo).coerceAtLeast(1e-6)
            return raw.map { v ->
                if (hi <= 1e-6) {
                    0.25f
                } else {
                    (0.14 + 0.84 * ((v - lo) / span).coerceIn(0.0, 1.0)).toFloat()
                }
            }
        }
    }
}
