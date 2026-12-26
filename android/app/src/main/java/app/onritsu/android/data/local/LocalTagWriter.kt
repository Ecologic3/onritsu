package app.onritsu.android.data.local

import android.app.RecoverableSecurityException
import android.content.ContentResolver
import android.content.Context
import android.content.IntentSender
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.data.readableMessage
import app.onritsu.android.data.resultOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

@Serializable
data class LocalTagEdit(
    val title: String,
    val artist: String,
    val album: String?,
    val albumArtist: String?,
    val trackNumber: Int?,
    val discNumber: Int?,
    val year: Int?,
    val genre: String?,
)

/** What an edit does with the cover in the file. */
sealed interface CoverEdit {
    data object Keep : CoverEdit

    data object Remove : CoverEdit

    class Replace(val bytes: ByteArray) : CoverEdit
}

sealed interface TagWriteResult {
    data object Done : TagWriteResult

    /** Android needs the user's consent first: launch [sender], then retry the same write. */
    data class NeedsConsent(val sender: IntentSender) : TagWriteResult

    data class Failed(val message: String) : TagWriteResult
}

/**
 * Writes tags into on-device files (imported, folder and MediaStore tracks). The tags go into a
 * copy first, so a file the tag writer cannot handle is never touched.
 */
class LocalTagWriter(
    private val context: Context,
    private val writeTags: (path: String, edit: LocalTagEdit, cover: String?) -> Unit = CoreTagBridge::writeTags,
    private val nativeAvailable: () -> Boolean = { CoreTagBridge.isNativeLoaded },
) {
    val isAvailable: Boolean
        get() = nativeAvailable()

    suspend fun write(
        track: TrackEntity,
        edit: LocalTagEdit,
        cover: CoverEdit = CoverEdit.Keep,
    ): TagWriteResult = withContext(Dispatchers.IO) {
        if (!isAvailable) return@withContext TagWriteResult.Failed("Tag editing is not available in this build")
        // A saved server track is only a copy: the next sync would undo the edit.
        if (track.remoteId != null) return@withContext TagWriteResult.Failed("Needs a connection to the server")
        val uri = track.localUri?.takeIf { it.isNotBlank() }?.let { Uri.parse(it) }
            ?: return@withContext TagWriteResult.Failed("Not an on-device file")
        if (edit.title.isBlank() || edit.artist.isBlank()) {
            return@withContext TagWriteResult.Failed("Title and artist are required")
        }
        val dir = File(context.cacheDir, "tags_${UUID.randomUUID()}")
        try {
            if (uri.scheme != ContentResolver.SCHEME_FILE) consentFor(uri)?.let { return@withContext it }
            dir.mkdirs()
            val picture = when (cover) {
                CoverEdit.Keep -> null
                CoverEdit.Remove -> ""
                is CoverEdit.Replace -> File(dir, "cover").apply { writeBytes(cover.bytes) }.path
            }
            if (uri.scheme == ContentResolver.SCHEME_FILE) {
                writeImported(File(uri.path!!), edit, picture)
            } else {
                writeThroughResolver(uri, track.format, dir, edit, picture)
            }
            TagWriteResult.Done
        } catch (e: SecurityException) {
            consentFrom(e, uri) ?: TagWriteResult.Failed("No write access to this file")
        } catch (e: Exception) {
            TagWriteResult.Failed(e.readableMessage())
        } finally {
            dir.deleteRecursively()
        }
    }

    /** The app's own files are swapped in one step. */
    private fun writeImported(file: File, edit: LocalTagEdit, picture: String?) {
        // Hidden, so a scan running meanwhile does not pick it up.
        val copy = File(file.parentFile, ".${UUID.randomUUID()}.${file.extension}")
        try {
            file.copyTo(copy)
            writeTags(copy.path, edit, picture)
            if (!copy.renameTo(file)) throw IOException("File could not be replaced")
        } finally {
            copy.delete()
        }
    }

    private suspend fun writeThroughResolver(uri: Uri, format: String, dir: File, edit: LocalTagEdit, picture: String?) {
        val original = File(dir, "original.$format")
        val edited = File(dir, "edited.$format")
        val resolver = context.contentResolver
        (resolver.openInputStream(uri) ?: throw IOException("File cannot be read")).use { input ->
            original.outputStream().use { input.copyTo(it) }
        }
        original.copyTo(edited)
        writeTags(edited.path, edit, picture)
        // From here on the user's file is being rewritten, so this must run to the end.
        withContext(NonCancellable) {
            val replaced = resultOf { replaceContent(uri, edited) }
            val error = replaced.exceptionOrNull() ?: return@withContext rescan(uri)
            // Without write access nothing was changed. Otherwise put the original content back.
            if (error !is SecurityException) resultOf { replaceContent(uri, original) }
            throw error
        }
    }

    private fun replaceContent(uri: Uri, source: File) {
        val target = context.contentResolver.openFileDescriptor(uri, "rwt")
            ?: throw IOException("File cannot be written")
        target.use { descriptor ->
            val out = FileOutputStream(descriptor.fileDescriptor)
            source.inputStream().use { it.copyTo(out) }
            out.fd.sync()
            if (descriptor.statSize != source.length()) throw IOException("File could not be written completely")
        }
    }

    /** Lets the media library read the new tags. */
    private fun rescan(uri: Uri) {
        if (uri.authority != MediaStore.AUTHORITY) return
        @Suppress("DEPRECATION")
        val path = runCatching {
            context.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: return
        MediaScannerConnection.scanFile(context, arrayOf(path), null, null)
    }

    /** Android 11 and newer ask before an app may change media files of other apps. */
    private fun consentFor(uri: Uri): TagWriteResult? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || uri.authority != MediaStore.AUTHORITY) return null
        val writable = try {
            context.contentResolver.openFileDescriptor(uri, "rw")?.close()
            true
        } catch (_: SecurityException) {
            false
        }
        if (writable) return null
        return TagWriteResult.NeedsConsent(
            MediaStore.createWriteRequest(context.contentResolver, listOf(uri)).intentSender,
        )
    }

    private fun consentFrom(error: SecurityException, uri: Uri): TagWriteResult? = when {
        Build.VERSION.SDK_INT == Build.VERSION_CODES.Q && error is RecoverableSecurityException ->
            TagWriteResult.NeedsConsent(error.userAction.actionIntent.intentSender)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && uri.authority == MediaStore.AUTHORITY ->
            TagWriteResult.NeedsConsent(
                MediaStore.createWriteRequest(context.contentResolver, listOf(uri)).intentSender,
            )
        else -> null
    }
}
