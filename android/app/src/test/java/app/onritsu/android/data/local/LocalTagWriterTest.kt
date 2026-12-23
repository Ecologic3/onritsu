package app.onritsu.android.data.local

import app.onritsu.android.data.AndroidDataTest
import app.onritsu.android.data.localTrack
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException

class LocalTagWriterTest : AndroidDataTest() {
    private val dir by lazy { File(context.filesDir, "Imported").apply { mkdirs() } }
    private val file by lazy { File(dir, "song.mp3") }
    private val track by lazy { localTrack("1").copy(localUri = android.net.Uri.fromFile(file).toString()) }
    private val edit = LocalTagEdit("Title", "Artist", null, null, null, null, null, null)

    @Before
    fun createFile() = file.writeText("original")

    private fun write(track: app.onritsu.android.data.db.TrackEntity = this.track, writeTags: (String, LocalTagEdit) -> Unit) =
        runBlocking { LocalTagWriter(context, writeTags) { true }.write(track, edit) }

    @Test
    fun replacesTheFileWithTheTaggedCopy() {
        val result = write { path, edit ->
            assertEquals("original", file.readText())
            File(path).appendText("+${edit.title}")
        }
        assertEquals(TagWriteResult.Done, result)
        assertEquals("original+Title", file.readText())
        assertEquals(listOf("song.mp3"), dir.list()!!.toList())
    }

    @Test
    fun aFailedWriteLeavesTheFileAlone() {
        val result = write { path, _ ->
            File(path).writeText("broken")
            throw IOException("Unsupported file")
        }
        assertTrue(result is TagWriteResult.Failed)
        assertEquals("original", file.readText())
        assertEquals(listOf("song.mp3"), dir.list()!!.toList())
    }

    @Test
    fun savedServerTracksAreNotEditedInPlace() {
        val result = write(track.copy(remoteId = "r")) { _, _ -> throw AssertionError() }
        assertEquals(TagWriteResult.Failed("Needs a connection to the server"), result)
    }

    @Test
    fun withoutTheNativeLibraryNothingIsTouched() = runBlocking {
        val writer = LocalTagWriter(context, { _, _ -> throw AssertionError() }) { false }
        assertTrue(writer.write(track, edit) is TagWriteResult.Failed)
    }
}
