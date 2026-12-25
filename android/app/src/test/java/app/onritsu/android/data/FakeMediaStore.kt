package app.onritsu.android.data

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import org.robolectric.Robolectric
import java.io.File
import java.io.FileNotFoundException

/** The songs of the phone as the system keeps them, enough of it to store and list them. */
class FakeMediaStore : ContentProvider() {
    val rows = LinkedHashMap<Long, ContentValues>()
    var isFull = false

    fun file(id: Long) = File(context!!.cacheDir, "media_$id")

    override fun onCreate() = true

    override fun insert(uri: Uri, values: ContentValues?): Uri {
        val id = rows.size + 1L
        rows[id] = ContentValues(values).apply { put(MediaStore.Audio.Media._ID, id) }
        return ContentUris.withAppendedId(uri, id)
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (isFull) throw FileNotFoundException("No space left")
        return ParcelFileDescriptor.open(file(ContentUris.parseId(uri)), ParcelFileDescriptor.parseMode(mode))
    }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int {
        rows.getValue(ContentUris.parseId(uri)).putAll(values)
        return 1
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int {
        file(ContentUris.parseId(uri)).delete()
        return if (rows.remove(ContentUris.parseId(uri)) != null) 1 else 0
    }

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor {
        val cursor = MatrixCursor(projection!!)
        if (!uri.path.orEmpty().contains("audio")) return cursor
        rows.values
            .filter { it.getAsInteger(MediaStore.Audio.Media.IS_PENDING) == 0 }
            .filter {
                selectionArgs == null || selectionArgs.toList() ==
                    listOf(it.getAsString(MediaStore.Audio.Media.RELATIVE_PATH), it.getAsString(MediaStore.Audio.Media.DISPLAY_NAME))
            }
            .forEach { row -> cursor.addRow(projection.map { row.get(it) }) }
        return cursor
    }

    override fun getType(uri: Uri): String? = null

    companion object {
        fun install(): FakeMediaStore = Robolectric.buildContentProvider(FakeMediaStore::class.java).create(MediaStore.AUTHORITY).get()
    }
}
