package app.onritsu.android.data

import app.onritsu.android.data.db.TrackEntity

data class AlbumKey(
    val name: String,
    val artist: String,
    val isSingles: Boolean,
)

data class AlbumGroup(
    val key: AlbumKey,
    val tracks: List<TrackEntity>,
)

object TrackGrouping {
    fun albumKeyFor(track: TrackEntity): AlbumKey {
        val cleanAlbum = track.album?.trim().takeUnless { it.isNullOrEmpty() }
        val displayArtist = track.albumArtist?.trim().takeUnless { it.isNullOrEmpty() } ?: track.artist
        return AlbumKey(
            name = cleanAlbum ?: "Singles",
            artist = displayArtist,
            isSingles = cleanAlbum == null,
        )
    }

    fun groupAlbums(tracks: List<TrackEntity>): List<AlbumGroup> =
        tracks
            .groupBy { albumKeyFor(it) }
            .entries
            .map { (k, v) -> AlbumGroup(k, v) }
            .sortedWith(
                compareBy<AlbumGroup>(
                    { it.key.name.lowercase() },
                    { it.key.artist.lowercase() },
                    { it.key.isSingles },
                ),
            )

    /**
     * Maps a pre-filter queue start index onto the post-filter playable list,
     * preserving the exact selected track (or next nearest playable track) instead
     * of blindly indexing by the raw pre-filter offset.
     */
    fun mapStartIndexAfterFilter(
        original: List<TrackEntity>,
        filtered: List<TrackEntity>,
        startIndex: Int,
    ): Int {
        if (filtered.isEmpty() || original.isEmpty()) return 0
        val clamped = startIndex.coerceIn(0, original.lastIndex)
        val filteredIndexById = filtered.withIndex().associate { (i, t) -> t.id to i }
        for (i in clamped..original.lastIndex) {
            filteredIndexById[original[i].id]?.let { return it }
        }
        for (i in (clamped - 1) downTo 0) {
            filteredIndexById[original[i].id]?.let { return it }
        }
        return 0
    }
}
