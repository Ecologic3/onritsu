package app.onritsu.android.player

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import app.onritsu.android.OnritsuApp
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.ui.loadSmallCover
import kotlinx.coroutines.runBlocking
import java.io.FileNotFoundException

/** The covers for a car, which cannot open the app's files or sign in to the server. Closed to every app without a grant. */
class CoverProvider : ContentProvider() {
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val app = context?.applicationContext as OnritsuApp
        val cover = runBlocking { uri.lastPathSegment?.let { app.repository.dao.getTrackById(it) } }
            ?.let { app.repository.resolveCoverModel(it) }
            ?: throw FileNotFoundException("No cover")
        // Loaded on the thread that writes, as it can come from the server.
        return openPipeHelper(uri, MIME_TYPE, null, cover) { output, _, _, _, model ->
            val bitmap = model?.let { runBlocking { loadSmallCover(app, it, COVER_SIZE) } }
            // Fails when the car has seen enough.
            runCatching {
                ParcelFileDescriptor.AutoCloseOutputStream(output).use { bitmap?.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            }
        }
    }

    override fun getType(uri: Uri): String = MIME_TYPE

    override fun onCreate(): Boolean = true

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, args: Array<String>?, order: String?): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<String>?): Int = 0

    override fun delete(uri: Uri, selection: String?, args: Array<String>?): Int = 0

    companion object {
        private const val COVER_SIZE = 320
        private const val MIME_TYPE = "image/jpeg"

        private fun root(context: Context): Uri = Uri.parse("content://${context.packageName}.covers/tracks")

        /** Another cover has another address, so a car does not keep showing the old one. */
        fun uriOf(context: Context, track: TrackEntity): Uri = root(context).buildUpon()
            .appendPath(track.id)
            .appendQueryParameter("v", track.coverHash ?: track.coverPath?.substringAfterLast('/').orEmpty())
            .build()

        fun openTo(context: Context, packageName: String) = context.grantUriPermission(
            packageName,
            root(context),
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
        )
    }
}
