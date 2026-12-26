package app.onritsu.android.data.local

import app.onritsu.android.data.db.TrackEntity

enum class LocalSource { IMPORTED, FOLDER, MEDIA_STORE }

/** Tags the system media library already knows, which saves opening the file. */
data class MediaStoreTags(
    val title: String?,
    val artist: String?,
    val album: String?,
    val albumArtist: String?,
    val genre: String?,
    val durationMs: Long,
    val trackNumber: Int?,
    val discNumber: Int?,
    val year: Int?,
) {
    fun orElse(other: MediaStoreTags?) = MediaStoreTags(
        title = title ?: other?.title,
        artist = artist ?: other?.artist,
        album = album ?: other?.album,
        albumArtist = albumArtist ?: other?.albumArtist,
        genre = genre ?: other?.genre,
        durationMs = durationMs.takeIf { it > 0L } ?: other?.durationMs ?: 0L,
        trackNumber = trackNumber ?: other?.trackNumber,
        discNumber = discNumber ?: other?.discNumber,
        year = year ?: other?.year,
    )
}

/** An audio file as listed by the scanner, before any tags are read. */
data class LocalFile(
    val source: LocalSource,
    val uri: String,
    /** Same for one document reached through two overlapping folders. */
    val documentKey: String = uri,
    val relPath: String,
    val size: Long,
    val modifiedAt: Long,
    val addedAtSec: Long = modifiedAt / 1000L,
    /** Set for imported files, which play straight from disk. */
    val path: String? = null,
    val lyricsUri: String? = null,
    val mediaStoreTags: MediaStoreTags? = null,
) {
    val name: String get() = relPath.substringAfterLast('/')
    val folderName: String get() = relPath.substringBeforeLast('/', "").substringAfterLast('/')
    val extension: String get() = name.substringAfterLast('.', "").lowercase()
}

data class LocalListing(
    val files: List<LocalFile>,
    /** Folders where the listing broke off: what was not seen there may still exist. */
    val incompleteRoots: Set<String> = emptySet(),
)

data class LocalScanPlan(
    /** Same file, same content. */
    val unchanged: List<Pair<TrackEntity, LocalFile>>,
    /** Known track whose file changed or moved. */
    val changed: List<Pair<TrackEntity, LocalFile>>,
    val added: List<LocalFile>,
    val missingIds: List<String>,
)

object LocalScanPlanner {
    /** Files that several sources report are listed once; imported comes first, then folders. */
    fun withoutDuplicates(files: List<LocalFile>): List<LocalFile> {
        val seenDocuments = HashSet<String>()
        val sourceByContent = HashMap<String, LocalSource>()
        return files.sortedBy { it.source }.filter { file ->
            if (!seenDocuments.add(file.documentKey)) return@filter false
            if (file.size <= 0L) return@filter true
            // Two files of one source are always two songs, even with equal names.
            val first = sourceByContent.getOrPut("${file.name.lowercase()}|${file.size}") { file.source }
            first == file.source
        }
    }

    /**
     * Compares the listing with the known tracks. Tracks are matched by their address first. What
     * is left over on both sides is matched by content, so a moved file, a returning SD card or a
     * folder that was added again keeps its favorites, plays and playlist entries.
     */
    fun plan(existing: List<TrackEntity>, listing: LocalListing): LocalScanPlan {
        val files = withoutDuplicates(listing.files)
        val byUri = HashMap<String, TrackEntity>()
        existing.forEach { row -> row.localUri?.let { byUri[it] = row } }

        val matched = HashSet<String>()
        val unchanged = ArrayList<Pair<TrackEntity, LocalFile>>()
        val changed = ArrayList<Pair<TrackEntity, LocalFile>>()
        val unknown = ArrayList<LocalFile>()
        for (file in files) {
            val row = byUri[file.uri]
            if (row == null || !matched.add(row.id)) {
                unknown += file
            } else if (row.fileSize == file.size && row.fileModifiedAt == file.modifiedAt) {
                unchanged += row to file
            } else {
                changed += row to file
            }
        }

        val candidates = existing.filterTo(ArrayList()) { it.id !in matched && it.fileSize > 0L }
        val byName = candidates.groupBy { contentKey(it.fileName(), it.fileSize) }
        val byTime = candidates.filter { it.fileModifiedAt > 0L }.groupBy { it.fileSize to it.fileModifiedAt / FAT_TIME_MS }
        val added = ArrayList<LocalFile>()
        for (file in unknown) {
            val sameName = byName[contentKey(file.name, file.size)].orEmpty().filter { it.id !in matched }
            val row = sameName.maxByOrNull { commonTail(it.relPath, file.relPath) }
                ?: byTime[file.size to file.modifiedAt / FAT_TIME_MS].orEmpty()
                    .filter { it.id !in matched && it.format == file.extension }
                    .singleOrNull()
            if (row != null && file.size > 0L) {
                matched += row.id
                changed += row to file
            } else {
                added += file
            }
        }

        val missing = existing.filter { row ->
            row.id !in matched && row.missingSince == null &&
                listing.incompleteRoots.none { root -> row.localUri.orEmpty().startsWith(root) }
        }.map { it.id }
        return LocalScanPlan(unchanged, changed, added, missing)
    }

    private fun TrackEntity.fileName() = relPath.substringAfterLast('/')

    private fun contentKey(name: String, size: Long) = "${name.lowercase()}|$size"

    /** Number of path parts that agree, counted from the file name upwards. */
    fun commonTail(a: String, b: String): Int {
        val left = a.lowercase().split('/').asReversed()
        val right = b.lowercase().split('/').asReversed()
        return left.zip(right).takeWhile { (x, y) -> x == y }.size
    }

    /** Memory cards store times in steps of two seconds. */
    private const val FAT_TIME_MS = 2_000L
}
