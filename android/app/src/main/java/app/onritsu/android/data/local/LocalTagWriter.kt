package app.onritsu.android.data.local

import android.content.Context
import android.content.IntentSender
import app.onritsu.android.data.db.TrackEntity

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

sealed interface TagWriteResult {
    data object Done : TagWriteResult

    /** Android needs the user's consent first: launch [sender], then retry the same write. */
    data class NeedsConsent(val sender: IntentSender) : TagWriteResult

    data class Failed(val message: String) : TagWriteResult
}

/** Writes tags into on-device files (imported, folder and MediaStore tracks). */
class LocalTagWriter(private val context: Context) {
    val isAvailable: Boolean
        get() = CoreTagBridge.isNativeLoaded

    suspend fun write(track: TrackEntity, edit: LocalTagEdit): TagWriteResult =
        TagWriteResult.Failed("Tag editing is not available in this build")
}
