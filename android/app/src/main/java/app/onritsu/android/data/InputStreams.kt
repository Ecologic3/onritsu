package app.onritsu.android.data

import java.io.ByteArrayOutputStream
import java.io.InputStream

/** The whole stream, or null when it is longer than [limit]. */
internal fun InputStream.readAtMost(limit: Int): ByteArray? {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(64 * 1024)
    while (true) {
        val count = read(buffer)
        if (count < 0) return out.toByteArray()
        out.write(buffer, 0, count)
        if (out.size() > limit) return null
    }
}
