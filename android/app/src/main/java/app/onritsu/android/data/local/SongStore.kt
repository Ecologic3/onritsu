package app.onritsu.android.data.local

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.annotation.RequiresApi
import app.onritsu.source.SourceFile
import java.io.File
import java.io.IOException

/** Stores songs that were fetched on the phone, in its music folder, where other apps see them too. */
class SongStore(
    private val context: Context,
    /** Takes them up to Android 9, where the music folder needs a permission. */
    private val privateDir: File,
    private val writeTags: (path: String, edit: LocalTagEdit, cover: String?) -> Unit = CoreTagBridge::writeTags,
) {
    /** Returns the address under which the scan finds the song. The same file is not stored twice, another song of the same name becomes "name (2)". */
    fun store(song: SourceFile): Uri {
        val tags = LocalTagEdit(song.title, song.artist.orEmpty(), song.album, null, null, null, null, null)
        writeTags(song.file.path, tags, song.cover?.let { squareCover(it) }?.path)
        val folders = listOfNotNull(song.artist, song.album).map { safeName(it) }
        val name = "${safeName(song.title)}.${song.file.extension.lowercase()}"
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            storeShared(song.file, folders, name)
        } else {
            storePrivate(song.file, folders, name)
        }
    }

    private fun storePrivate(file: File, folders: List<String>, name: String): Uri {
        val folder = folders.fold(privateDir) { dir, folder -> File(dir, folder) }
        var known = File(folder, name)
        val free = ImportedFiles.freeName(name) { candidate ->
            known = File(folder, candidate)
            if (known.exists()) sameContent(known.inputStream(), file.inputStream()) else null
        } ?: return Uri.fromFile(known)
        folder.mkdirs()
        // Hidden, so a scan running meanwhile does not pick it up.
        val copy = File(folder, ".$free")
        file.copyTo(copy, overwrite = true)
        val target = File(folder, free)
        if (!copy.renameTo(target)) throw IOException("Song could not be saved")
        return Uri.fromFile(target)
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun storeShared(file: File, folders: List<String>, name: String): Uri {
        val folder = (listOf(Environment.DIRECTORY_MUSIC, "Onritsu") + folders).joinToString("/", postfix = "/")
        val resolver = context.contentResolver
        var known: Uri? = null
        val free = ImportedFiles.freeName(name) { candidate ->
            known = idOf(folder, candidate)?.let { address(it) }
            // One that cannot be read is not known to be the same.
            known?.let { uri -> runCatching { sameContent(resolver.openInputStream(uri)!!, file.inputStream()) }.getOrDefault(false) }
        }
        if (free == null) return known!!
        val row = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, free)
            put(MediaStore.Audio.Media.MIME_TYPE, MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension) ?: "audio/*")
            put(MediaStore.Audio.Media.RELATIVE_PATH, folder)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), row)
            ?: throw IOException("Song could not be saved")
        try {
            (resolver.openOutputStream(uri) ?: throw IOException("Song could not be saved")).use { out ->
                file.inputStream().use { it.copyTo(out) }
            }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return address(ContentUris.parseId(uri))
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun address(id: Long): Uri =
        ContentUris.withAppendedId(MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL), id)

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun idOf(folder: String, name: String): Long? = context.contentResolver.query(
        MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
        arrayOf(MediaStore.Audio.Media._ID),
        "${MediaStore.Audio.Media.RELATIVE_PATH} = ? AND ${MediaStore.Audio.Media.DISPLAY_NAME} = ?",
        arrayOf(folder, name),
        null,
    )?.use { if (it.moveToFirst()) it.getLong(0) else null }

    /** Covers of videos are wide. A picture that cannot be read is left out. */
    private fun squareCover(picture: File): File? {
        val image = BitmapFactory.decodeFile(picture.path) ?: return null
        val side = minOf(image.width, image.height)
        val square = Bitmap.createBitmap(image, (image.width - side) / 2, (image.height - side) / 2, side, side)
        val result = if (side > MAX_COVER) Bitmap.createScaledBitmap(square, MAX_COVER, MAX_COVER, true) else square
        val file = File(picture.parentFile, "square.jpg")
        file.outputStream().use { result.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        return file
    }

    companion object {
        /** Artist and album of a stored song as folders, without the ones they are in on this phone. */
        fun folderOf(relPath: String): String =
            relPath.substringBeforeLast('/', "").removePrefix("${Environment.DIRECTORY_MUSIC}/Onritsu").removePrefix("Imported").trim('/')

        private const val MAX_COVER = 1000
        private const val MAX_NAME = 100

        /** Of the 255 that fit, the rest is for the extension and a number. */
        private const val MAX_NAME_BYTES = 200

        internal fun safeName(name: String): String {
            var short = name.replace(Regex("""[/\\:*?"<>|\p{Cntrl}]"""), "_").take(MAX_NAME)
            while (short.toByteArray().size > MAX_NAME_BYTES || short.lastOrNull()?.isHighSurrogate() == true) short = short.dropLast(1)
            return short.trim('.', ' ').ifEmpty { "_" }
        }
    }
}
