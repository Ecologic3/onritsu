package app.onritsu.android.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.view.Choreographer
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.lifecycle.ViewModelProvider
import app.onritsu.android.MainActivity
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.player.PlayerHarness
import app.onritsu.android.player.track
import coil.Coil
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.robolectric.Robolectric
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowWindowManagerGlobal
import java.time.Duration
import kotlin.coroutines.ContinuationInterceptor

/** Runs the real activity on the real player and database. Taps are touch events, what is on the screen is read like a screen reader does. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
abstract class UiHarness : PlayerHarness() {
    protected lateinit var activity: ActivityController<MainActivity>

    protected class Found(val window: View, val node: SemanticsNode) {
        val text: String
            get() = node.config.getOrNull(SemanticsProperties.EditableText)?.text ?: spoken

        /** What is read out for it: the description or the texts. */
        val spoken: String
            get() = parts.joinToString(" ")

        private val parts: List<String>
            get() = node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }

        fun isCalled(label: String): Boolean = label in parts || text == label || spoken.startsWith("$label ")
    }

    @Before
    fun holdFrames() {
        // Otherwise a frame that asks for the next one keeps the main thread busy forever.
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(FRAME_MS))
        renewDispatcher()
        Coil.setImageLoader(app.newImageLoader())
        // This one keeps the application of the first test.
        ViewModelProvider.AndroidViewModelFactory::class.java.getDeclaredField("_instance").apply { isAccessible = true }.set(null, null)
    }

    /** Compose keeps one dispatcher for the whole process, with the clock of the first test. That one stands still by now. */
    private fun renewDispatcher() {
        val dispatcher = AndroidUiDispatcher.Main[ContinuationInterceptor]!!
        fun Any.set(name: String, value: Any) = javaClass.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
        val clock = dispatcher.javaClass.getDeclaredField("frameClock").apply { isAccessible = true }.get(dispatcher)!!
        dispatcher.set("choreographer", Choreographer.getInstance())
        clock.set("choreographer", Choreographer.getInstance())
        dispatcher.set("scheduledTrampolineDispatch", false)
        dispatcher.set("scheduledFrameDispatch", false)
    }

    @After
    fun leaveApp() {
        if (::activity.isInitialized) activity.pause().stop().destroy()
    }

    /** Songs of a server that cannot be reached. Scanning the phone does not remove them. */
    protected fun serverSongs(vararg ids: String, change: (TrackEntity) -> TrackEntity = { it }): List<TrackEntity> {
        app.repository.prefs.serverUrl = "http://localhost:9"
        app.repository.prefs.bearerToken = "token"
        val songs = ids.map { id ->
            change(track(id, Uri.fromFile(wav(id, 30)).toString(), 30_000L).copy(source = "remote", remoteId = "remote $id", libraryId = "lib"))
        }
        runBlocking { app.repository.dao.insertTracks(songs) }
        return songs
    }

    protected fun launch() {
        activity = Robolectric.buildActivity(MainActivity::class.java).setup()
        settle()
    }

    /** Only what the app saved is left, as when the system ended its process in the background. */
    protected fun relaunch() {
        val saved = Bundle()
        activity.pause().stop().saveInstanceState(saved).destroy()
        activity = Robolectric.buildActivity(MainActivity::class.java).setup(saved)
        settle()
    }

    /** As with a mouse or a keyboard, where the system gives every new window a focus. */
    protected fun leaveTouchMode() {
        ShadowWindowManagerGlobal::class.java.getDeclaredMethod("setInTouchMode", Boolean::class.javaPrimitiveType)
            .apply { isAccessible = true }
            .invoke(null, false)
    }

    protected val model: MainViewModel
        get() = ViewModelProvider(activity.get())[MainViewModel::class.java]

    /** The windows of the app, the last one on top. */
    protected val windows: List<View>
        get() {
            val type = Class.forName("android.view.WindowManagerGlobal")
            val views = type.getDeclaredField("mViews").apply { isAccessible = true }
            return (views.get(type.getMethod("getInstance").invoke(null)) as List<*>).map { it as View }
        }

    protected fun settle(ms: Long = 800L) = repeat((ms / STEP_MS).toInt()) { step() }

    /** Compose does its layout while drawing, which nothing asks for here. */
    private fun step() {
        advance(STEP_MS)
        windows.forEach { it.draw(NOWHERE) }
    }

    private fun roots(view: View): List<ViewRootForTest> =
        listOfNotNull(view as? ViewRootForTest) + ((view as? ViewGroup)?.let { group -> (0 until group.childCount).flatMap { roots(group.getChildAt(it)) } }.orEmpty())

    protected fun nodes(window: View): List<Found> =
        roots(window).flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true) }.map { Found(window, it) }

    /** Everything on the screen, the top window first. */
    protected fun nodes(): List<Found> = windows.reversed().flatMap { nodes(it) }

    private fun Found.isVisible(): Boolean {
        val bounds = node.boundsInWindow
        return bounds.width > 0 && bounds.height > 0 && bounds.right > 0 && bounds.left < window.width
    }

    protected fun all(label: String): List<Found> = nodes().filter { it.isVisible() && it.isCalled(label) }

    protected fun has(label: String): Boolean = all(label).isNotEmpty()

    /** Waits for the database and the other real threads. */
    protected fun await(label: String, nth: Int = 0): Found {
        try {
            waitFor(label) {
                step()
                all(label).size > nth
            }
        } catch (e: IllegalStateException) {
            throw AssertionError("No \"$label\" in ${texts()}", e)
        }
        return all(label)[nth]
    }

    protected fun find(matches: (SemanticsNode) -> Boolean): SemanticsNode = nodes().first { it.isVisible() && matches(it.node) }.node

    /** The text as it is drawn. */
    protected fun layoutOf(text: String): TextLayoutResult {
        val node = windows.flatMap { roots(it) }
            .flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = false) }
            .first { it.config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text == text }
        val results = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!(results)
        return results.single()
    }

    protected fun touch(window: View, at: Offset) {
        val now = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(now, SystemClock.uptimeMillis(), action, at.x, at.y, 0)
            window.dispatchTouchEvent(event)
            event.recycle()
            advance(40)
        }
        settle()
    }

    /** Puts a finger on the middle of [label] and moves it to [y], where it stays for [holdMs] before it is lifted. */
    protected fun drag(label: String, holdMs: Long = 200L, y: (Offset) -> Float) {
        val found = await(label)
        val from = found.node.boundsInWindow.center
        val to = y(from)
        val start = SystemClock.uptimeMillis()
        fun send(action: Int, at: Float) {
            val event = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, from.x, at, 0)
            found.window.dispatchTouchEvent(event)
            event.recycle()
        }
        send(MotionEvent.ACTION_DOWN, from.y)
        settle(40)
        for (i in 1..5) {
            send(MotionEvent.ACTION_MOVE, from.y + (to - from.y) * i / 5)
            settle(20)
        }
        settle(holdMs)
        send(MotionEvent.ACTION_UP, to)
        settle()
    }

    protected fun tap(label: String, nth: Int = 0) = await(label, nth).let { touch(it.window, it.node.boundsInWindow.center) }

    protected fun scrollToTheEnd() = scroll(1e6f)

    protected fun scroll(by: Float) {
        find { it.config.contains(SemanticsActions.ScrollBy) }.config[SemanticsActions.ScrollBy].action!!(0f, by)
        // A tap on a page that still moves only stops it.
        settle(1_000)
    }

    /** Everything that is read out for the visible part of the app. */
    protected fun texts(): List<String> = nodes().filter { it.isVisible() }.map { it.text }.filter { it.isNotBlank() }

    protected fun type(label: String, text: String) {
        val field = nodes().first { it.node.config.contains(SemanticsActions.SetText) && it.node.config.getOrNull(SemanticsProperties.ContentDescription) == listOf(label) }
        field.node.config[SemanticsActions.SetText].action!!(AnnotatedString(text))
        settle()
    }

    protected fun press(keyCode: Int) {
        val window = windows.last()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) window.dispatchKeyEvent(KeyEvent(action, keyCode))
        settle()
    }

    /** Back goes to the window on top. */
    protected fun back() {
        if (windows.size > 1) press(KeyEvent.KEYCODE_BACK) else activity.get().onBackPressedDispatcher.onBackPressed()
        settle()
    }

    private companion object {
        const val FRAME_MS = 16L
        const val STEP_MS = 20L
        val NOWHERE = Canvas(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888))
    }
}
