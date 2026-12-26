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
    val name: String,
    val subfolder: String,
    /** Set for a song that was fetched on this phone. Nobody picked it, so it is in no list of files. */
    val newSongId: String? = null,
) {
    val key: String get() = "$libraryId|$subfolder|$uri"
}

enum class UploadState(val isFinal: Boolean) {
    WAITING(false),
    UPLOADING(false),
    ADDED(true),
    DUPLICATE(true),
    FAILED(true),
    CANCELLED(true),
}

/** One file of an upload batch. [error] says why it failed. */
data class UploadRow(
    val key: String,
    val name: String,
    val state: UploadState = UploadState.WAITING,
    val error: String? = null,
)

/** For example "12 songs added, 1 already in library, 2 failed". */
fun uploadSummary(rows: List<UploadRow>): String {
    val counts = rows.groupingBy { it.state }.eachCount()
    val added = counts[UploadState.ADDED] ?: 0
    return listOfNotNull(
        if (added == 1) "1 song added" else "$added songs added",
        counts[UploadState.DUPLICATE]?.let { "$it already in library" },
        counts[UploadState.FAILED]?.let { "$it failed" },
    ).joinToString(", ")
}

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

/**
 * Android keeps 128 such permissions for an app, from Android 11 on 512, and drops the oldest ones
 * beyond that. Those would be the music folders.
 */
private const val MAX_HELD_PERMISSIONS = 100

/**
 * Keeps the files readable after the screen that picked them is gone, where the provider allows it.
 * Of many files only the last ones, which wait the longest.
 */
fun Context.holdReadAccess(uris: List<Uri>) {
    val free = MAX_HELD_PERMISSIONS - contentResolver.persistedUriPermissions.size
    uris.takeLast(free.coerceAtLeast(0)).forEach { uri ->
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }
}

fun Context.releaseReadAccess(uri: Uri) {
    runCatching { contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
}

/** Gives back what uploads still hold that were cancelled or cut off. [folderUris] stay readable. */
fun Context.releaseReadAccessExcept(folderUris: Set<String>) =
    contentResolver.persistedUriPermissions.map { it.uri }.filter { it.toString() !in folderUris }.forEach { releaseReadAccess(it) }
