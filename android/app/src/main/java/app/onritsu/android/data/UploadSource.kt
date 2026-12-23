package app.onritsu.android.data

import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okio.BufferedSink
import okio.source
import java.io.FileNotFoundException

data class UploadItem(
    val libraryId: String,
    val uri: Uri,
    val subfolder: String,
)

/** Sends a picked file straight from its provider, without a copy in the app's storage. */
class UriRequestBody(
    private val resolver: ContentResolver,
    private val uri: Uri,
) : RequestBody() {
    private val length: Long by lazy {
        runCatching { resolver.openAssetFileDescriptor(uri, "r")?.use { it.length } }.getOrNull()
            ?.takeIf { it > 0L }
            ?: runCatching {
                resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)
                    ?.use { if (it.moveToFirst() && !it.isNull(0)) it.getLong(0) else null }
            }.getOrNull()?.takeIf { it > 0L }
            ?: -1L
    }

    override fun contentType(): MediaType = "application/octet-stream".toMediaType()

    override fun contentLength(): Long = length

    override fun writeTo(sink: BufferedSink) {
        val input = resolver.openInputStream(uri) ?: throw FileNotFoundException()
        input.source().use { sink.writeAll(it) }
    }
}

/** Keeps the files readable after the screen that picked them is gone, where the provider allows it. */
fun Context.holdReadAccess(uris: List<Uri>) = uris.forEach { uri ->
    runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
}

fun Context.releaseReadAccess(uri: Uri) {
    runCatching { contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
}
