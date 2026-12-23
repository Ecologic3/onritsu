package app.onritsu.android.player

import app.onritsu.android.data.db.TrackEntity

internal fun track(id: String, localUri: String? = null, durationMs: Long = 180_000L): TrackEntity =
    TrackEntity(
        id = id,
        source = "local",
        localUri = localUri,
        relPath = "$id.wav",
        format = "wav",
        durationMs = durationMs,
        title = "Title $id",
        artist = "Artist $id",
    )

internal fun tracks(vararg ids: String): List<TrackEntity> = ids.map { track(it) }

internal val PlayQueue.ids: List<String>
    get() = entries.map { it.track.id }
