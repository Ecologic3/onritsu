package app.onritsu.android.data

import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.data.local.LocalTagEdit
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

val TrackEntity.tags: LocalTagEdit
    get() = LocalTagEdit(title, artist, album, albumArtist, trackNumber, discNumber, year, genre)

/** The tags before the edits in [TrackEntity.tagsBefore], or null without any. */
val TrackEntity.editedFrom: LocalTagEdit?
    get() = tagsBefore?.let { runCatching { Json.decodeFromString<LocalTagEdit>(it) }.getOrNull() }

fun LocalTagEdit.toSaved(): String = Json.encodeToString(this)

/** The tags of the [server] with what was edited here. What the server has other than [before] stays as it is there. */
fun mergeTags(before: LocalTagEdit, edited: LocalTagEdit, server: LocalTagEdit): LocalTagEdit {
    fun text(field: LocalTagEdit.() -> String?): String? =
        if (before.field() != edited.field() && plainText(before.field()) == plainText(server.field())) edited.field() else server.field()

    fun number(field: LocalTagEdit.() -> Int?): Int? =
        if (before.field() != edited.field() && before.field() == server.field()) edited.field() else server.field()
    return LocalTagEdit(
        title = text { title } ?: server.title,
        artist = text { artist } ?: server.artist,
        album = text { album },
        albumArtist = text { albumArtist },
        trackNumber = number { trackNumber },
        discNumber = number { discNumber },
        year = number { year },
        genre = text { genre },
    )
}
