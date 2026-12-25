package app.onritsu.android.ui

import app.onritsu.android.data.db.TrackEntity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TagFormTest {
    private val track = TrackEntity(
        id = "remote_1",
        source = "remote",
        remoteId = "1",
        relPath = "a.flac",
        format = "flac",
        durationMs = 1_000L,
        title = "Usseewa",
        artist = "Ado",
        albumArtist = "Ado",
        album = "Kyougen",
        trackNumber = 3,
        discNumber = 1,
        year = 2020,
        genre = "J-Pop",
    )

    @Test
    fun unchangedFormWritesBackTheSameValues() {
        val edit = TagForm.from(track).toEdit()
        assertEquals(track.title, edit.title)
        assertEquals(track.albumArtist, edit.albumArtist)
        assertEquals(track.trackNumber, edit.trackNumber)
        assertEquals(track.discNumber, edit.discNumber)
        assertEquals(track.year, edit.year)
        assertTrue(TagEditorState(track, TagEditTarget.SERVER).isUnchanged)
    }

    @Test
    fun emptyFieldsAreCleared() {
        val edit = TagForm.from(track)
            .copy(album = " ", albumArtist = "", trackNumber = "", discNumber = "", year = "", genre = "")
            .toEdit()
        assertNull(edit.album)
        assertNull(edit.albumArtist)
        assertNull(edit.trackNumber)
        assertNull(edit.discNumber)
        assertNull(edit.year)
        assertNull(edit.genre)
    }

    @Test
    fun titleAndArtistCannotBeCleared() {
        val form = TagForm.from(track)
        assertNull(form.validate())
        assertEquals("Title is required", form.copy(title = "  ").validate())
        assertEquals("Artist is required", form.copy(artist = "").validate())
        for (year in listOf("20x0", "0", "999")) assertEquals("Year is not valid", form.copy(year = year).validate())
        for (year in listOf("1000", "9999")) assertNull(form.copy(year = year).validate())
        assertNull(form.copy(year = "", trackNumber = "").validate())
    }

    @Test
    fun numberFieldsKeepDigitsOnly() {
        assertEquals("2020", TagForm.digits("2020-10"))
        assertEquals("12", TagForm.digits("1/2"))
        assertEquals("", TagForm.digits("abc"))
    }

    @Test
    fun editingIsOfferedOnlyWhereItCanBeWritten() {
        val local = track.copy(id = "local_1", source = "local", remoteId = null)
        assertEquals(TagEditTarget.SERVER, tagEditTarget(track, serverConnected = true, readOnlyLibraries = emptySet(), writerAvailable = false))
        assertEquals(TagEditTarget.DEVICE, tagEditTarget(local, serverConnected = true, readOnlyLibraries = emptySet(), writerAvailable = true))
        assertNull(tagEditTarget(local, serverConnected = true, readOnlyLibraries = emptySet(), writerAvailable = false))
        val kept = track.copy(libraryId = "lib", offlinePath = "/data/1.flac")
        assertNull(tagEditTarget(kept, serverConnected = true, readOnlyLibraries = setOf("lib"), writerAvailable = true))
        assertNull(tagEditTarget(track, serverConnected = false, readOnlyLibraries = emptySet(), writerAvailable = true))
        assertNull(tagEditTarget(kept, serverConnected = false, readOnlyLibraries = emptySet(), writerAvailable = true))
    }

    @Test
    fun bigCoversAreScaledDownAndStayUnderTheRequestLimit() {
        assertEquals(1500 to 1500, CoverImage.fitWithin(1500, 1500))
        assertEquals(2000 to 1500, CoverImage.fitWithin(4000, 3000))
        assertEquals(1 to 2000, CoverImage.fitWithin(1, 40_000))
        assertTrue(CoverImage.fitsRequest(8 * 1024 * 1024))
        assertFalse(CoverImage.fitsRequest(9 * 1024 * 1024))
    }

    @Test
    fun recognisesTheFormatsTheServerStores() {
        assertEquals("image/jpeg", CoverImage.mimeOf(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0)))
        assertEquals("image/png", CoverImage.mimeOf(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D)))
        assertEquals("image/webp", CoverImage.mimeOf("RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)))
        assertNull(CoverImage.mimeOf("GIF89a".toByteArray()))
        assertNull(CoverImage.mimeOf(ByteArray(0)))
    }
}
