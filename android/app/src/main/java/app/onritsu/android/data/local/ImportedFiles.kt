package app.onritsu.android.data.local

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream
import java.util.UUID

/** What the app a file comes from calls it. */
internal fun Context.nameOf(uri: Uri): String =
    runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull() ?: uri.lastPathSegment.orEmpty()

/** Closes both. */
internal fun sameContent(a: InputStream, b: InputStream): Boolean {
    a.buffered().use { left ->
        b.buffered().use { right ->
            while (true) {
                val x = left.read()
                if (x != right.read()) return false
                if (x < 0) return true
            }
        }
    }
}

/** Copies files other apps share into the app's own folder. */
class ImportedFiles(private val context: Context, private val dir: File) {
    /** Less two seconds, because some file systems count time in steps that long. */
    private val startedAt = System.currentTimeMillis() - 2_000L

    /** A name for the file behind [uri], with an audio extension if one can be found out. */
    fun nameOf(uri: Uri): String {
        return audioFileName(context.nameOf(uri), context.contentResolver.getType(uri))
    }

    /**
     * Never overwrites: other content under a known name is stored as "name (2).ext". Returns false
     * for a file that is there already.
     */
    fun import(uri: Uri): Boolean {
        val name = nameOf(uri)
        require(LocalScanner.isAudio(name)) { "Unsupported format" }
        val temp = File(dir, ".${UUID.randomUUID()}.tmp")
        try {
            val input = context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException()
            input.use { from -> temp.outputStream().use { from.copyTo(it) } }
            require(temp.length() > 0L) { "File is empty" }
            val target = freeName(name) { File(dir, it).takeIf { file -> file.exists() }?.let { file -> file.length() == temp.length() && sameContent(file.inputStream(), temp.inputStream()) } }
                ?: return false
            check(temp.renameTo(File(dir, target))) { "File could not be saved" }
            return true
        } finally {
            temp.delete()
        }
    }

    /** What an import, a tag edit or a fetched song left behind when the app was killed. */
    fun deleteLeftovers() {
        dir.walk().filter { it.isFile && it.name.startsWith(".") && it.lastModified() < startedAt }.toList().forEach { it.delete() }
        context.cacheDir.listFiles { file -> TEMPORARY.any { file.name.startsWith(it) } && file.lastModified() < startedAt }
            ?.forEach { it.deleteRecursively() }
    }

    companion object {
        /** Folders of the tag editor and of songs that are being fetched. */
        private val TEMPORARY = listOf("tags_", "fetch_")
        private val EXTENSION_BY_TYPE = mapOf(
            "audio/mpeg" to "mp3",
            "audio/mp3" to "mp3",
            "audio/flac" to "flac",
            "audio/x-flac" to "flac",
            "audio/ogg" to "ogg",
            "application/ogg" to "ogg",
            "audio/opus" to "opus",
            "audio/mp4" to "m4a",
            "audio/m4a" to "m4a",
            "audio/x-m4a" to "m4a",
            "audio/aac" to "aac",
            "audio/wav" to "wav",
            "audio/x-wav" to "wav",
            "audio/vnd.wave" to "wav",
            "audio/webm" to "webm",
        )

        fun audioFileName(shown: String?, mimeType: String?): String {
            val clean = shown.orEmpty().substringAfterLast('/')
                .replace(Regex("""[/\\:*?"<>|\p{Cntrl}]"""), "_")
                // A leading dot would hide the file from the scan.
                .trimStart('.', ' ')
                .trim()
                .ifEmpty { "shared_${System.currentTimeMillis()}" }
            if (LocalScanner.isAudio(clean)) return clean
            val extension = EXTENSION_BY_TYPE[mimeType?.lowercase()] ?: return clean
            return "$clean.$extension"
        }

        /**
         * The first free variant of [name]. [compare] returns null when a name is free, otherwise
         * whether that file has the same content, in which case there is nothing to store.
         */
        fun freeName(name: String, compare: (String) -> Boolean?): String? {
            val stem = name.substringBeforeLast('.', name)
            val extension = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
            var number = 1
            while (true) {
                val candidate = if (number == 1) name else "$stem ($number)$extension"
                val same = compare(candidate) ?: return candidate
                if (same) return null
                number++
            }
        }
    }
}
