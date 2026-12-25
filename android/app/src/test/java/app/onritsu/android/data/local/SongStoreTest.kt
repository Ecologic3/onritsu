package app.onritsu.android.data.local

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.provider.MediaStore
import app.onritsu.android.data.FakeMediaStore
import app.onritsu.source.SourceFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileNotFoundException

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = android.app.Application::class)
class SongStoreTest {
    private val context = RuntimeEnvironment.getApplication()
    private val written = mutableListOf<Pair<LocalTagEdit, String?>>()
    private val store = SongStore(context, File(context.filesDir, "songs")) { _, edit, cover -> written += edit to cover }
    private lateinit var media: FakeMediaStore

    @Before
    fun installMediaStore() {
        media = FakeMediaStore.install()
    }

    private fun song(title: String = "Glass", artist: String? = "Vela", album: String? = "Tide", cover: File? = null) =
        SourceFile(File(context.cacheDir, "song.opus").apply { writeText("sound") }, title, artist, album, cover)

    @Test
    fun aSongIsStoredOnceWithItsTags() {
        val address = store.store(song())
        assertEquals("content://media/external/audio/media/1", address.toString())
        assertEquals("sound", media.file(1).readText())
        val row = media.rows.getValue(1)
        assertEquals("Music/Onritsu/Vela/Tide/", row.getAsString(MediaStore.Audio.Media.RELATIVE_PATH))
        assertEquals("Glass.opus", row.getAsString(MediaStore.Audio.Media.DISPLAY_NAME))
        assertEquals(LocalTagEdit("Glass", "Vela", "Tide", null, null, null, null, null) to null, written.single())

        assertEquals(address, store.store(song()))
        assertEquals(1, media.rows.size)
        store.store(song(album = null))
        assertEquals("Music/Onritsu/Vela/", media.rows.getValue(2).getAsString(MediaStore.Audio.Media.RELATIVE_PATH))
    }

    @Test
    fun nothingIsLeftOfASongThatDoesNotFit() {
        media.isFull = true
        assertThrows(FileNotFoundException::class.java) { store.store(song()) }
        assertTrue(media.rows.isEmpty())
    }

    @Test
    fun aWideCoverIsCutToASquare() {
        val picture = File(context.cacheDir, "cover")
        picture.outputStream().use { Bitmap.createBitmap(1280, 720, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }
        store.store(song(cover = picture))
        val cover = BitmapFactory.decodeFile(written.single().second)
        assertEquals(720 to 720, cover.width to cover.height)

        picture.writeText("not a picture")
        store.store(song("Copper", cover = picture))
        assertNull(written.last().second)
    }

    @Test
    fun namesFitIntoTheFileSystem() {
        assertEquals("AC_DC", SongStore.safeName("AC/DC"))
        assertEquals("What_", SongStore.safeName("What?"))
        assertEquals("_", SongStore.safeName("..."))
        assertEquals("Mr", SongStore.safeName(" Mr. "))
        assertEquals(100, SongStore.safeName("a".repeat(300)).length)
    }
}
