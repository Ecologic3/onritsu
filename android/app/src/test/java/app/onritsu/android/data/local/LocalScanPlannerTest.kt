package app.onritsu.android.data.local

import org.junit.Assert.assertEquals
import org.junit.Test

class LocalScanPlannerTest {
    private fun file(source: LocalSource, uri: String, relPath: String, size: Long, documentKey: String = uri) =
        LocalFile(source = source, uri = uri, documentKey = documentKey, relPath = relPath, size = size, modifiedAt = 1L)

    @Test
    fun aFileSeenByTwoSourcesIsListedOnceWithImportedFirst() {
        val media = file(LocalSource.MEDIA_STORE, "ms1", "Music/song.opus", 500L)
        val imported = file(LocalSource.IMPORTED, "imp1", "Imported/song.opus", 500L)
        val other = file(LocalSource.MEDIA_STORE, "ms2", "Music/other.opus", 400L)
        val kept = LocalScanPlanner.withoutDuplicates(listOf(media, imported, other))
        assertEquals(listOf("imp1", "ms2"), kept.map { it.uri })
    }

    @Test
    fun equalNamesInDifferentAlbumsAreBothKept() {
        val a = file(LocalSource.MEDIA_STORE, "ms1", "A/01 - Intro.mp3", 500L)
        val b = file(LocalSource.MEDIA_STORE, "ms2", "B/01 - Intro.mp3", 500L)
        assertEquals(2, LocalScanPlanner.withoutDuplicates(listOf(a, b)).size)
    }

    @Test
    fun overlappingFoldersListADocumentOnce() {
        val outer = file(LocalSource.FOLDER, "tree/Music/doc", "Rock/a.mp3", 500L, documentKey = "doc")
        val inner = file(LocalSource.FOLDER, "tree/Rock/doc", "a.mp3", 500L, documentKey = "doc")
        assertEquals(listOf("tree/Music/doc"), LocalScanPlanner.withoutDuplicates(listOf(outer, inner)).map { it.uri })
    }

    @Test
    fun comparesPathsFromTheFileName() {
        assertEquals(2, LocalScanPlanner.commonTail("Music/A/x.mp3", "Card/a/X.mp3"))
        assertEquals(0, LocalScanPlanner.commonTail("a.mp3", "b.mp3"))
    }
}
