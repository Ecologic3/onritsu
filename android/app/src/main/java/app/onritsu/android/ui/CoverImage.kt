package app.onritsu.android.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlin.math.max
import kotlin.math.roundToInt

class PickedCover(val base64: String, val mime: String)

/** Reads a picked image and shrinks it when needed, so the tag request stays under the server's 12 MiB limit. */
object CoverImage {
    const val MAX_REQUEST_BYTES = 12 * 1024 * 1024
    private const val MAX_EDGE = 2000
    private const val MAX_ORIGINAL_BYTES = 3 * 1024 * 1024
    private const val JPEG_QUALITY = 90

    /** Room left for the other fields of the request. */
    private const val REQUEST_OVERHEAD = 256 * 1024

    suspend fun load(context: Context, uri: Uri): PickedCover = withContext(Dispatchers.IO) {
        val original = context.contentResolver.openInputStream(uri)?.use { it.readAtMost(MAX_ORIGINAL_BYTES) }
        val mime = original?.let { mimeOf(it) }
        if (original != null && mime != null) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(original, 0, original.size, bounds)
            if (bounds.outWidth > 0 && max(bounds.outWidth, bounds.outHeight) <= MAX_EDGE) {
                return@withContext PickedCover(encode(original), mime)
            }
        }
        val bitmap = decodeScaled(context, uri)
        val shrunk = ByteArrayOutputStream().use { out ->
            bitmap.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)
            bitmap.recycle()
            out.toByteArray()
        }
        if (!fitsRequest(shrunk.size)) throw IOException("Cover image too large")
        PickedCover(encode(shrunk), "image/jpeg")
    }

    /** Size after scaling so the longer edge is at most [maxEdge]. Never scales up. */
    fun fitWithin(width: Int, height: Int, maxEdge: Int = MAX_EDGE): Pair<Int, Int> {
        val longest = max(width, height)
        if (longest <= maxEdge) return width to height
        val scale = maxEdge.toDouble() / longest
        return (width * scale).roundToInt().coerceAtLeast(1) to (height * scale).roundToInt().coerceAtLeast(1)
    }

    fun fitsRequest(byteCount: Int): Boolean =
        (byteCount + 2L) / 3L * 4L + REQUEST_OVERHEAD <= MAX_REQUEST_BYTES

    /** The formats the server stores as they are; anything else is converted to JPEG first. */
    fun mimeOf(bytes: ByteArray): String? = when {
        bytes.startsWith(0xFF, 0xD8, 0xFF) -> "image/jpeg"
        bytes.startsWith(0x89, 0x50, 0x4E, 0x47) -> "image/png"
        bytes.startsWith(0x52, 0x49, 0x46, 0x46) && bytes.size > 12 &&
            String(bytes, 8, 4, Charsets.US_ASCII) == "WEBP" -> "image/webp"
        else -> null
    }

    private fun ByteArray.startsWith(vararg head: Int): Boolean =
        size >= head.size && head.indices.all { this[it] == head[it].toByte() }

    private fun encode(bytes: ByteArray): String = Base64.encodeToString(bytes, Base64.NO_WRAP)

    /** The whole stream, or null when it is longer than [limit]. */
    private fun InputStream.readAtMost(limit: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val n = read(buffer)
            if (n < 0) return out.toByteArray()
            out.write(buffer, 0, n)
            if (out.size() > limit) return null
        }
    }

    private fun decodeScaled(context: Context, uri: Uri): Bitmap {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val (w, h) = fitWithin(info.size.width, info.size.height)
                decoder.setTargetSize(w, h)
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val (w, h) = fitWithin(bounds.outWidth, bounds.outHeight)
        val options = BitmapFactory.Options().apply {
            inSampleSize = (max(bounds.outWidth, bounds.outHeight) / max(w, h).coerceAtLeast(1)).coerceAtLeast(1)
        }
        val decoded = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: throw IOException("Cover image not supported")
        val (tw, th) = fitWithin(decoded.width, decoded.height)
        return if (tw == decoded.width && th == decoded.height) decoded else Bitmap.createScaledBitmap(decoded, tw, th, true)
    }
}
