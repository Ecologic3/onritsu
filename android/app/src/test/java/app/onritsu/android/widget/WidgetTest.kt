package app.onritsu.android.widget

import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.util.SizeF
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.RemoteViews
import android.widget.TextView
import androidx.glance.GlanceId
import androidx.glance.action.actionParametersOf
import androidx.glance.appwidget.compose
import app.onritsu.android.MainActivity
import app.onritsu.android.data.db.TagUpdate
import app.onritsu.android.player.PlayerHarness
import app.onritsu.android.player.RepeatMode
import coil.Coil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.GraphicsMode
import java.io.File

@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WidgetTest : PlayerHarness() {
    private val widgets = listOf(OnritsuWidget(), OnritsuCoverWidget())

    /** The views a launcher would show in [width] dp. */
    private fun render(widget: PlayerWidget, width: Int): ViewGroup {
        var made: RemoteViews? = null
        scope.launch(Dispatchers.Default) { made = widget.compose(app) }
        waitFor("the widget") { made != null }
        val apply = RemoteViews::class.java.getMethod(
            "apply",
            Context::class.java,
            ViewGroup::class.java,
            Class.forName("android.widget.RemoteViews\$InteractionHandler"),
            SizeF::class.java,
        )
        val parent = FrameLayout(app)
        parent.addView(apply.invoke(made, app, parent, null, SizeF(width.toFloat(), 64f)) as View)
        return parent
    }

    private fun View.all(): List<View> = listOf(this) + ((this as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { group.getChildAt(it).all() } }.orEmpty())

    /** Texts and buttons from left to right. */
    private fun View.shown(): List<String> = all().mapNotNull { (it as? TextView)?.text?.toString() ?: it.contentDescription?.toString() }

    private fun View.cover(): Bitmap? = all().firstNotNullOfOrNull { ((it as? ImageView)?.drawable as? BitmapDrawable)?.bitmap }

    @Before
    fun renewImageLoader() {
        // There is one per process, which would still belong to the application of an earlier test.
        Coil.setImageLoader(app.newImageLoader())
    }

    @Test
    fun showTheSongAndGoBackToTheNameOfTheApp() {
        for (widget in widgets) assertEquals(listOf("Onritsu", "Previous", "Play", "Next"), render(widget, 300).shown())

        val file = File(app.cacheDir, "cover.png")
        file.outputStream().use { Bitmap.createBitmap(600, 600, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val songs = songs("a", "b").map { it.copy(coverPath = file.path) }
        runBlocking { songs.forEach { app.repository.dao.setCoverPath(it.id, it.coverPath) } }
        playback.playList(songs)
        // The simulated speaker is fast and would be at the next song soon.
        while (playback.state.value.repeatMode != RepeatMode.ONE) playback.cycleRepeat()
        waitFor("playback") { player?.isPlaying == true }
        for (widget in widgets) assertEquals(listOf("Title a", "Artist a", "Previous", "Pause", "Next"), render(widget, 300).shown())
        assertNull(render(widgets[0], 300).cover())
        val cover = render(widgets[1], 300).cover()!!
        assertEquals(128 to 128, cover.width to cover.height)
        assertEquals(Color.RED, cover.getPixel(64, 64))

        playback.clearQueue()
        for (widget in widgets) assertEquals(listOf("Onritsu", "Previous", "Play", "Next"), render(widget, 300).shown())
        assertNull(render(widgets[1], 300).cover())
    }

    @Test
    fun narrowOnesLeaveOutPrevious() {
        assertEquals(listOf("Onritsu", "Play", "Next"), render(widgets[0], 190).shown())
        assertEquals(listOf("Onritsu", "Previous", "Play", "Next"), render(widgets[0], 225).shown())
        assertEquals(listOf("Onritsu", "Play", "Next"), render(widgets[1], 250).shown())
    }

    @Test
    fun playStartsAllSongsInTheirOrder() {
        songs("c", "a", "b")
        runBlocking {
            for ((id, artist) in listOf("c" to "Aimer", "a" to "Zutomayo", "b" to "ado")) {
                app.repository.dao.updateTags(TagUpdate(id, "Title $id", artist, null, null, null, null, null, null, updatedAt = 1L))
            }
        }
        tapPlay()
        waitFor("playback") { player?.isPlaying == true }
        assertEquals(listOf("b", "c", "a"), playback.state.value.queue.map { it.id })
        assertEquals("All songs", playback.state.value.source?.name)
    }

    @Test
    fun playOpensTheAppWithoutSongs() {
        tapPlay()
        var started: Intent? = null
        waitFor("the app") { shadowOf(app as Application).nextStartedActivity.also { started = it } != null }
        assertEquals(MainActivity::class.java.name, started?.component?.className)
    }

    private fun tapPlay() {
        scope.launch(Dispatchers.Default) { PlayPauseAction().onAction(app, object : GlanceId {}, actionParametersOf()) }
    }
}
