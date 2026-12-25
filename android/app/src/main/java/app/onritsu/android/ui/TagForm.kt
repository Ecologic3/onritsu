package app.onritsu.android.ui

import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.data.local.LocalTagEdit

enum class TagEditTarget { SERVER, DEVICE }

/** Where an edit would be written, or null when this track cannot be edited right now. */
fun tagEditTarget(
    track: TrackEntity,
    serverConnected: Boolean,
    readOnlyLibraries: Set<String>,
    writerAvailable: Boolean,
): TagEditTarget? = when {
    // Signed out, a song kept from the server is only a copy. Signing in again would undo the edit.
    track.remoteId != null -> TagEditTarget.SERVER.takeIf { serverConnected && track.libraryId !in readOnlyLibraries }
    track.isAvailableOffline && writerAvailable -> TagEditTarget.DEVICE
    else -> null
}

data class TagForm(
    val title: String,
    val artist: String,
    val albumArtist: String,
    val album: String,
    val trackNumber: String,
    val discNumber: String,
    val year: String,
    val genre: String,
) {
    fun validate(): String? = when {
        title.isBlank() -> "Title is required"
        artist.isBlank() -> "Artist is required"
        !isNumberOrEmpty(trackNumber) -> "Track number is not valid"
        !isNumberOrEmpty(discNumber) -> "Disc number is not valid"
        year.isNotBlank() && year.trim().toIntOrNull() !in 1000..9999 -> "Year is not valid"
        else -> null
    }

    /** Null in the result means the field is cleared. */
    fun toEdit(): LocalTagEdit = LocalTagEdit(
        title = title.trim(),
        artist = artist.trim(),
        album = album.trim().ifEmpty { null },
        albumArtist = albumArtist.trim().ifEmpty { null },
        trackNumber = trackNumber.trim().toIntOrNull(),
        discNumber = discNumber.trim().toIntOrNull(),
        year = year.trim().toIntOrNull(),
        genre = genre.trim().ifEmpty { null },
    )

    companion object {
        fun from(track: TrackEntity): TagForm = TagForm(
            title = track.title,
            artist = track.artist,
            albumArtist = track.albumArtist.orEmpty(),
            album = track.album.orEmpty(),
            trackNumber = track.trackNumber?.toString().orEmpty(),
            discNumber = track.discNumber?.toString().orEmpty(),
            year = track.year?.toString().orEmpty(),
            genre = track.genre.orEmpty(),
        )

        fun digits(raw: String): String = raw.filter { it in '0'..'9' }.take(4)

        private fun isNumberOrEmpty(raw: String): Boolean =
            raw.isBlank() || raw.trim().toIntOrNull()?.let { it >= 0 } == true
    }
}
