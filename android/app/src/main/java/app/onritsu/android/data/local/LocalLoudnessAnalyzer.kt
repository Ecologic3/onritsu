package app.onritsu.android.data.local

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Process
import app.onritsu.android.data.AudioMath
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

/** What one pass over the samples of a file gives. */
class AudioAnalysis(
    /** Null for silence and very short files. */
    val gainDb: Double?,
    /** See [WaveformMeter.result]. */
    val waveform: ByteArray?,
)

/** Measures EBU R128 loudness and the waveform of on-device files, so both work without a server. */
class LocalLoudnessAnalyzer(private val context: Context) {
    /** One low-priority thread: a scan must neither stutter playback nor use several decoders. */
    private val dispatcher = Executors.newSingleThreadExecutor { task ->
        Thread(
            {
                Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
                task.run()
            },
            "loudness",
        )
    }.asCoroutineDispatcher()

    /** Null when the file cannot be decoded. */
    suspend fun analyze(uri: Uri): AudioAnalysis? = withContext(dispatcher) {
        try {
            measure(uri, coroutineContext)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private fun measure(uri: Uri, job: CoroutineContext): AudioAnalysis? {
        val extractor = MediaExtractor()
        try {
            val path = uri.path
            if (uri.scheme == "file" && path != null) {
                extractor.setDataSource(path)
            } else {
                extractor.setDataSource(context, uri, null)
            }
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")
            } ?: return null
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
            val sink = PcmSink()
            if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
                sink.setFormat(format)
                readRaw(extractor, format, sink, job)
            } else {
                decode(extractor, format, mime, sink, job)
            }
            return sink.result()
        } finally {
            extractor.release()
        }
    }

    /** Uncompressed files come out of the extractor as they are. */
    private fun readRaw(extractor: MediaExtractor, format: MediaFormat, sink: PcmSink, job: CoroutineContext) {
        val buffer = ByteBuffer.allocateDirect(format.intOr(MediaFormat.KEY_MAX_INPUT_SIZE, 0).coerceAtLeast(1 shl 18))
            .order(ByteOrder.nativeOrder())
        while (true) {
            job.ensureActive()
            buffer.window(0, buffer.capacity())
            val size = extractor.readSampleData(buffer, 0)
            if (size < 0) return
            buffer.window(0, size)
            sink.add(buffer)
            extractor.advance()
        }
    }

    private fun decode(
        extractor: MediaExtractor,
        format: MediaFormat,
        mime: String,
        sink: PcmSink,
        job: CoroutineContext,
    ) {
        val codec = MediaCodec.createDecoderByType(mime)
        try {
            codec.configure(format, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var idleRounds = 0
            while (true) {
                job.ensureActive()
                var progressed = false
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (index >= 0) {
                        progressed = true
                        val size = extractor.readSampleData(codec.getInputBuffer(index)!!, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(index, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val index = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    progressed = true
                    sink.setFormat(codec.outputFormat)
                } else if (index >= 0) {
                    progressed = true
                    if (info.size > 0) {
                        if (!sink.hasFormat) sink.setFormat(codec.outputFormat)
                        val buffer = codec.getOutputBuffer(index)!!.order(ByteOrder.nativeOrder())
                        buffer.window(info.offset, info.offset + info.size)
                        sink.add(buffer)
                    }
                    codec.releaseOutputBuffer(index, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                idleRounds = if (progressed) 0 else idleRounds + 1
                check(idleRounds < MAX_IDLE_ROUNDS) { "Decoder stopped responding" }
            }
        } finally {
            runCatching { codec.stop() }
            codec.release()
        }
    }

    /** Feeds decoded PCM of any common sample format to the meters. */
    private class PcmSink {
        private var meter: LoudnessMeter? = null
        private var waveform: WaveformMeter? = null
        private var sampleRate = 0
        private var channels = 0
        private var encoding = AudioFormat.ENCODING_PCM_16BIT
        private var samples = FloatArray(0)

        val hasFormat: Boolean get() = meter != null

        fun setFormat(format: MediaFormat) {
            val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val count = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            encoding = format.intOr(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
            if (meter != null && rate == sampleRate && count == channels) return
            check(meter?.result() == null) { "Audio format changes inside the file" }
            sampleRate = rate
            channels = count
            meter = LoudnessMeter(rate, LoudnessMeter.weightsFor(count))
            waveform = WaveformMeter(count)
        }

        fun add(buffer: ByteBuffer) {
            val count = PcmSamples.read(buffer, encoding, samples) { samples = FloatArray(it); samples }
            meter!!.add(samples, count / channels)
            waveform!!.add(samples, count / channels)
        }

        fun result() = AudioAnalysis(
            gainDb = meter?.result()?.let { AudioMath.computeEvenVolumeGainDb(it.integratedLufs, it.truePeakDb) },
            waveform = waveform?.result(),
        )
    }

    private companion object {
        const val TIMEOUT_US = 10_000L
        const val MAX_IDLE_ROUNDS = 1_000

        fun MediaFormat.intOr(key: String, default: Int): Int = if (containsKey(key)) getInteger(key) else default
    }
}

/** Takes [Buffer] because ByteBuffer has no position and limit of its own before Android 9. */
internal fun Buffer.window(from: Int, to: Int) {
    clear()
    limit(to)
    position(from)
}

/** Converts raw PCM bytes to samples in the range -1..1. */
internal object PcmSamples {
    // Values of AudioFormat.ENCODING_*; the 24 and 32 bit ones only have names since Android 12.
    const val PCM_16BIT = 2
    const val PCM_8BIT = 3
    const val PCM_FLOAT = 4
    const val PCM_24BIT_PACKED = 21
    const val PCM_32BIT = 22

    /** Returns the number of samples. [grow] supplies a larger array when [into] is too small. */
    fun read(buffer: ByteBuffer, encoding: Int, into: FloatArray, grow: (Int) -> FloatArray): Int {
        val width = when (encoding) {
            PCM_8BIT -> 1
            PCM_16BIT -> 2
            PCM_24BIT_PACKED -> 3
            PCM_FLOAT, PCM_32BIT -> 4
            else -> error("Unsupported sample format $encoding")
        }
        val count = buffer.remaining() / width
        val out = if (into.size >= count) into else grow(count)
        for (i in 0 until count) {
            out[i] = when (encoding) {
                PCM_8BIT -> ((buffer.get().toInt() and 0xFF) - 128) / 128f
                PCM_16BIT -> buffer.getShort() / 32768f
                PCM_24BIT_PACKED -> {
                    val low = buffer.get().toInt() and 0xFF
                    val mid = buffer.get().toInt() and 0xFF
                    val high = buffer.get().toInt()
                    ((high shl 16) or (mid shl 8) or low) / 8_388_608f
                }
                PCM_FLOAT -> buffer.getFloat()
                else -> buffer.getInt() / 2_147_483_648f
            }
        }
        return count
    }
}
