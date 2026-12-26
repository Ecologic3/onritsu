package app.onritsu.android.ui

import android.app.SearchManager
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.core.view.WindowCompat
import app.onritsu.android.data.db.TagUpdate
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.player.PlaySource
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.Locale
import kotlin.math.abs

@Config(sdk = [34], qualifiers = "w390dp-h760dp-xhdpi")
class AppTest : UiHarness() {
    private val dao get() = app.repository.dao

    private fun loadPaused(tracks: List<TrackEntity>, index: Int = 0) {
        playback.playList(tracks, index, PlaySource("all", "All songs"))
        waitFor("playback") { player?.isPlaying == true }
        playback.togglePlayPause()
        waitFor("pause") { !playback.state.value.isPlaying }
        playback.seekTo(1_000L)
        settle()
    }

    private fun SemanticsNode.state() = config.getOrNull(SemanticsProperties.StateDescription)

    /** The bar is below the list, where the song has a row of its own. */
    private fun openPlayer() {
        tap("Title one Artist one", nth = all("Title one Artist one").lastIndex)
        await("Playing from")
    }

    private fun openPage(name: String) {
        tap("Menu")
        tap(name)
    }

    @Test
    fun settingsStayInViewBelowManyPlaylists() {
        runBlocking { repeat(30) { app.repository.createPlaylist("List $it").getOrThrow() } }
        launch()
        openPage("Settings")
        await("Appearance")
    }

    @Test
    fun whileAllSongsAreKeptNoneIsRemovedFromThePhone() {
        serverSongs("one") { it.copy(localUri = null, offlinePath = wav(it.id, 30).path) }
        launch()
        tap("More", nth = 1)
        await("Remove from phone")
        press(KeyEvent.KEYCODE_BACK)
        openPage("Settings")
        tap("Keep all songs on this phone")
        assertTrue(app.repository.prefs.keepAll)
        scroll(200f)
        tap("Sync songs over mobile data")
        assertTrue(app.repository.prefs.syncOnMobileData)
        openPage("All songs")
        tap("More", nth = 1)
        await("Edit tags")
        assertFalse(has("Remove from phone"))
    }

    @Test
    fun withAFullStorageTheAppWaitsForRoom() {
        serverSongs("one")
        app.hasRoomToStart = { false }
        launch()
        await("Not enough storage")
        assertFalse(has("All songs"))
        tap("Retry")
        await("Not enough storage")
        activity.pause().stop()
        app.hasRoomToStart = { true }
        activity.start().resume()
        settle()
        await("All songs")
        assertFalse(has("Not enough storage"))
    }

    @Test
    fun theThemeFollowsTheSystemUntilOneIsChosen() {
        fun isLight() = activity.get().window.let { WindowCompat.getInsetsController(it, it.decorView).isAppearanceLightStatusBars }
        fun system(night: Boolean) {
            RuntimeEnvironment.setQualifiers(if (night) "+night" else "+notnight")
            activity.configurationChange()
            settle()
        }
        fun choose(from: String, to: String) {
            tap("Theme $from")
            tap(to)
            await("Theme $to")
        }
        launch()
        openPage("Settings")
        await("Theme System")
        system(night = true)
        assertFalse(isLight())
        system(night = false)
        assertTrue(isLight())
        choose("System", "Dark")
        assertFalse(isLight())
        choose("Dark", "Light")
        system(night = true)
        assertTrue(isLight())
        relaunch()
        await("Theme Light")
        assertTrue(isLight())
        choose("Light", "System")
        system(night = true)
        assertFalse(isLight())
    }

    @Test
    fun theAssistantStartsSongsAndSaysWhenThereAreNone() {
        serverSongs("one", "two") { it.copy(offlinePath = wav(it.id, 30).path) }
        launch()
        fun ask(query: String) {
            activity.newIntent(Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).putExtra(SearchManager.QUERY, query))
            settle()
        }
        ask("title two")
        waitFor("playback") { player?.isPlaying == true }
        assertEquals("two", playback.state.value.currentTrack?.id)
        ask("polka")
        await("No matches")
        assertEquals("two", playback.state.value.currentTrack?.id)
        playback.togglePlayPause()
        waitFor("pause") { player?.isPlaying == false }
        ask("")
        waitFor("playback") { player?.isPlaying == true }
        assertEquals("two", playback.state.value.currentTrack?.id)
    }

    @Test
    fun theSelectionCountsOnlyWhatTheFilterShows() {
        serverSongs("one", "two", "three")
        launch()
        await("Title one")
        tap("Select")
        tap("Title one")
        tap("Title two")
        await("2 selected")
        assertEquals(true, await("Title one").node.config.getOrNull(SemanticsProperties.Selected))
        assertEquals(false, await("Title three").node.config.getOrNull(SemanticsProperties.Selected))

        tap("Filter")
        type("Filter", "two")
        await("1 selected")
        type("Filter", "three")
        await("0 selected")
        assertTrue(await("Play next").node.config.contains(SemanticsProperties.Disabled))
        // The empty place keeps the button, so the text can be typed again at once.
        tap("Clear")
        await("2 selected")
        assertTrue(find { it.config.contains(SemanticsActions.SetText) }.config[SemanticsProperties.Focused])
    }

    @Test
    fun aPlaylistForTheSelection() {
        serverSongs("one", "two")
        launch()
        await("Title one")
        tap("Select")
        tap("Title one")
        tap("Add to playlist")
        await("New playlist")
        tap("Cancel")
        assertNull(model.dialog)
        assertTrue(has("1 selected"))

        // Back closes only the dialog on top.
        tap("Add to playlist")
        tap("New playlist")
        assertEquals(3, windows.size)
        type("Name", "Mix")
        back()
        assertEquals(2, windows.size)
        assertTrue(has("1 selected"))
        assertNotNull(model.dialog)

        tap("New playlist")
        type("Name", "Mix")
        tap("Create")
        await("Added 1 song to \"Mix\"")
        assertNull(model.dialog)
        assertNull(model.selection)
        val playlist = runBlocking { dao.getPlaylists() }.single()
        assertEquals("Mix", playlist.name)
    }

    @Test
    fun aDialogStaysOpenWithTheReasonWhenTheServerCannotBeReached() {
        serverSongs("one")
        launch()
        model.dialog = OpenDialog.ChangePassword
        await("New password")
        type("Current password", "old password")
        type("New password", "new password")
        type("Repeat new password", "new password")
        tap("Change")
        await("Server unreachable")
        assertEquals(OpenDialog.ChangePassword, model.dialog)

        model.dialog = OpenDialog.AddImporter
        settle()
        assertFalse(has("Server unreachable"))
    }

    @Test
    fun signingOutWithoutSongsOnThePhoneAsksNothing() {
        val song = serverSongs("one").single()
        launch()
        openPage("Settings")
        scrollToTheEnd()
        tap("Sign out")
        waitFor("the end") { settle(100); !model.serverConnected }
        assertNull(model.dialog)
        assertNull(runBlocking { dao.getTrackById(song.id) })
    }

    @Test
    fun signingOutAsksAboutSongsOnThePhone() {
        val song = serverSongs("one") { it.copy(offlinePath = File(app.cacheDir, "one.wav").path) }.single()
        launch()
        openPage("Settings")
        scrollToTheEnd()
        tap("Sign out")
        await("1 song on this phone")
        tap("Keep songs")
        waitFor("the end") { settle(100); !model.serverConnected }
        assertEquals("one", runBlocking { dao.getTrackById(song.id) }?.id)
    }

    @Test
    fun aFolderOfFoldersHasNothingToSelectOrSort() {
        serverSongs("one", "two") { it.copy(relPath = "Band/${it.id}.wav") }
        launch()
        openPage("Folders")
        await("Band")
        assertFalse(has("Select"))
        assertFalse(has("Sort"))
        tap("Filter")
        type("Filter", "nothing")
        await("0 folders")
        type("Filter", "")
        tap("Band")
        await("Title one")
        assertTrue(has("Select"))
        assertTrue(has("Sort"))
    }

    @Test
    fun tagsOfALibraryWithoutWriteAccessAreNotOffered() {
        serverSongs("one")
        app.repository.prefs.readOnlyLibraries = setOf("lib")
        launch()
        await("Title one")
        tap("More", nth = all("More").lastIndex)
        await("Go to album")
        assertFalse(has("Edit tags"))
    }

    @Test
    fun aLateAnswerLeavesTheNextDialogOpen() {
        val songs = serverSongs("one", "two")
        launch()
        // The server cannot be reached, so saving fails. On a busy machine that can happen at once.
        do {
            model.openTagEditor(songs[0])
            model.updateTagForm(model.tagEditor!!.form.copy(title = "Other"))
            model.saveTags()
        } while (!model.tagEditor!!.busy)
        model.closeTagEditor()
        model.openTagEditor(songs[0])
        val reopened = model.tagEditor!!
        await("Tags not saved for Title one:")
        assertEquals(reopened, model.tagEditor)
        model.closeTagEditor()

        model.selection = setOf("one#1")
        model.addToPlaylist(runBlocking { app.repository.createPlaylist("Mix").getOrThrow() }, OpenDialog.PickPlaylist(songs, setOf("one#1")))
        model.dialog = OpenDialog.PickPlaylist(songs)
        model.selection = setOf("two#1")
        await("Added 2 songs to \"Mix\"")
        assertEquals(setOf("two#1"), model.selection)
        assertEquals(OpenDialog.PickPlaylist(songs), model.dialog)
    }

    @Test
    fun listsFollowFavoritesAndTags() {
        val songs = serverSongs("one", "two") { it.copy(isFavorite = true) }
        launch()
        openPage("Favorites")
        await("Title one")
        await("Title two")
        model.toggleFavorite(songs[0])
        waitFor("one song") { settle(100); !has("Title one") }
        assertTrue(has("1 / 0:30"))
        model.toggleFavorite(songs[0].copy(isFavorite = false))
        await("Title one")

        openPage("Artists")
        tap("Artist one")
        await("Title one")
        runBlocking { dao.updateTags(TagUpdate("one", "Title one", "Somebody", null, null, null, null, null, null, updatedAt = 1L)) }
        await("No songs")
        back()
        await("Somebody")
    }

    @Test
    fun theQueueOpensAtTheCurrentSong() {
        val songs = serverSongs(*Array(60) { "$it" })
        launch()
        loadPaused(songs, 40)
        openPage("Queue")
        await("Title 41")
        // Scrolled away, then opened again from Now playing.
        repeat(8) { find { it.config.contains(SemanticsActions.ScrollToIndex) }.config[SemanticsActions.ScrollToIndex].action!!(0); settle(200) }
        assertFalse(has("Title 41"))
        await("Title 0")
        model.playback.seekTo(1_000L)
        tap("Artist 40")
        await("Playing from")
        tap("Queue")
        await("Title 41")
        await("60 / 30:00")
    }

    @Test
    fun theSummaryKeepsItsPlaceWhileThePageLoads() {
        launch()
        val before = find { it.config.getOrNull(SemanticsProperties.Heading) != null && it.config[SemanticsProperties.Text].first().text == "All songs" }.boundsInWindow
        await("0 / 0:00 / 0 MB")
        val after = find { it.config.getOrNull(SemanticsProperties.Heading) != null && it.config[SemanticsProperties.Text].first().text == "All songs" }.boundsInWindow
        assertEquals(before, after)
    }

    @Test
    fun aTitleFromRightToLeftKeepsItsBeginning() {
        val title = "אבגדהוזחטיכלמנסעפצקרשת ".repeat(6).trim()
        serverSongs("one") { it.copy(title = title) }
        launch()
        await(title)
        val layout = layoutOf(title)
        assertEquals(ResolvedTextDirection.Rtl, layout.getParagraphDirection(0))
        assertTrue(layout.isLineEllipsized(0))
        // The first letter is at the right edge, the dots are at the left one.
        assertTrue(layout.getBoundingBox(0).right > layout.size.width * 0.9f)
        assertEquals(0f, layout.getLineLeft(0), 1f)
        assertTrue(layout.getLineEnd(0, visibleEnd = true) < title.length)
    }

    @Test
    fun aScreenReaderHearsTheStateOfToolsAndChoices() {
        val songs = serverSongs("one", "two")
        launch()
        loadPaused(songs)
        val bar = await("Title one Artist one", nth = 1).node
        assertEquals("Now playing", bar.config[SemanticsActions.OnClick].label)

        tap("Sort")
        assertEquals(true, await("Artist").node.config[SemanticsProperties.Selected])
        assertEquals(false, await("Title").node.config[SemanticsProperties.Selected])
        assertFalse(has("Default"))
        tap("Title")
        tap("Sort")
        assertEquals(true, await("Title").node.config[SemanticsProperties.Selected])
        back()

        openPlayer()
        for (tool in listOf("Speed", "Lyrics", "Equalizer")) {
            assertEquals(tool, "Off", await(tool).node.state())
            tap(tool)
            assertEquals(tool, "On", await(tool).node.state())
            tap(tool)
        }
        tap("Sleep")
        assertEquals(true, await("Off").node.config[SemanticsProperties.Selected])
        tap("End of song")
        tap("End of song")
        assertEquals(true, await("End of song", 0).node.config[SemanticsProperties.Selected])
        back()
        back()
        tap("Close player")
        assertFalse(playback.state.value.sleepEndOfTrack)
        assertFalse(has("Close player"))
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-land-mdpi")
    fun theFilterFieldTakesNoFocusByItself() {
        val songs = serverSongs("one", "two")
        leaveTouchMode()
        launch()
        await("Title one")
        fun focused() = nodes().filter { it.node.config.getOrNull(SemanticsProperties.Focused) == true }.map { it.spoken }
        assertEquals(emptyList<String>(), focused())
        // The keyboard still reaches everything.
        val seen = mutableSetOf<String>()
        repeat(40) {
            press(KeyEvent.KEYCODE_TAB)
            seen += focused()
        }
        assertTrue(seen.toString(), "Filter" in seen && "Settings" in seen && seen.any { it.startsWith("Title one") })

        loadPaused(songs)
        openNowPlayingAndBack()
        assertFalse("Filter" in focused())
    }

    private fun isCentered(line: String): Boolean {
        val cover = find { it.config.contains(SemanticsActions.ScrollToIndex) }.boundsInWindow
        val at = all(line).firstOrNull()?.node?.boundsInWindow ?: return false
        return abs(at.center.y - cover.center.y) < at.height
    }

    private fun openNowPlayingAndBack() {
        tap("Now playing")
        await("Playing from")
        back()
        await("Filter")
    }

    @Test
    @Config(qualifiers = "w360dp-h560dp-xhdpi")
    fun theCoverLeavesRoomForTheToolsOnASmallPhone() = assertToolsFit()

    @Test
    @Config(qualifiers = "w800dp-h400dp-land-xhdpi")
    fun theCoverIsOnTheLeftOnAPhoneOnItsSide() {
        assertToolsFit()
        val cover = find { it.config.contains(SemanticsProperties.ProgressBarRangeInfo) }.boundsInWindow
        assertTrue("$cover", cover.left > 800f * 2 * 0.3f)
    }

    @Test
    @Config(qualifiers = "w914dp-h411dp-land-xhdpi")
    fun theToolsFitOnALongPhoneOnItsSide() = assertToolsFit()

    private fun assertToolsFit() {
        val songs = serverSongs("one")
        launch()
        loadPaused(songs)
        openPlayer()
        val tools = await("Equalizer").node.boundsInWindow
        assertTrue("$tools in ${windows.first().height}", tools.height >= 44 * 2 && tools.bottom <= windows.first().height)
        tap("Equalizer")
        await("Preset")
    }

    @Test
    fun pagesAndFiltersOutliveTheProcess() {
        serverSongs("one", "two")
        launch()
        await("Title one")
        openPage("Favorites")
        openPage("All songs")
        tap("Filter")
        type("Filter", "two")
        relaunch()
        await("Title two")
        assertFalse(has("Title one"))
    }

    @Test
    fun aFolderWithoutAccessOpensThePickerAgain() {
        val folder = "content://com.android.externalstorage.documents/tree/primary%3AMusic"
        app.repository.prefs.localFolderUris = setOf(folder)
        runBlocking { app.repository.scanLocalLibrary() }
        launch()
        openPage("Add music")
        await("No access")
        tap("Music")
        val picker = shadowOf(activity.get()).nextStartedActivityForResult.intent
        assertEquals(Intent.ACTION_OPEN_DOCUMENT_TREE, picker.action)
        assertTrue(picker.getBooleanExtra("android.content.extra.SHOW_ADVANCED", false))
        assertTrue(picker.getBooleanExtra("android.provider.extra.SHOW_ADVANCED", false))
        @Suppress("DEPRECATION")
        assertEquals("$folder/document/primary%3AMusic", picker.getParcelableExtra<Uri>(DocumentsContract.EXTRA_INITIAL_URI).toString())
    }

    @Test
    fun theMenuButtonStaysWhenTheFilterFindsNothing() {
        serverSongs("one") { it.copy(relPath = "Music/one.flac") }
        serverSongs("two") { it.copy(relPath = "two.flac") }
        launch()
        await("Title one")
        tap("Filter")
        type("Filter", "nothing like this")
        await("No matches")
        assertTrue(await("More").node.config.contains(SemanticsProperties.Disabled))

        openPage("Folders")
        await("Title two")
        await("1 folder")
    }

    @Test
    fun lyricsJumpWithoutAnimations() {
        framesToALaterLine(animations = 0f).let { assertTrue("$it frames", it <= 4) }
    }

    @Test
    fun lyricsScrollWithAnimations() {
        assertTrue(framesToALaterLine(animations = 1f) > 5)
    }

    private fun framesToALaterLine(animations: Float): Int {
        Settings.Global.putFloat(app.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, animations)
        val file = File(app.cacheDir, "one.lrc")
        file.writeText((0 until 60).joinToString("\n") { "[00:%05.2f]Line $it".format(Locale.US, it * 0.5) })
        val songs = serverSongs("one") { it.copy(lyricsUri = Uri.fromFile(file).toString()) }
        launch()
        loadPaused(songs)
        openPlayer()
        tap("Lyrics")
        await("Line 2")
        settle(2_000)
        assertFalse(has("Line 50"))
        playback.seekTo(25_100L)
        waitFor("the position") { playback.position.value.positionMs == 25_100L }
        var frames = 0
        while (!isCentered("Line 50")) {
            settle(20)
            check(++frames < 200)
        }
        return frames
    }

    private fun mix(vararg ids: String): String = runBlocking {
        val songs = serverSongs(*ids)
        app.repository.createPlaylist("Mix", songs).getOrThrow().id
    }

    private fun songsOf(playlist: String) = runBlocking { dao.getPlaylistEntries(playlist).map { it.trackId } }

    private fun rowHeight() = await("Title two").node.boundsInWindow.height

    private fun openMix() {
        openPage("Mix")
        await("Title one")
    }

    @Test
    fun songsMoveOnlyByTheirHandlesAndOnlyWhileReordering() {
        val mix = mix("one", "two", "three", "four")
        launch()
        openMix()
        assertFalse(nodes().any { it.text.startsWith("Move ") })
        tap("Sort")
        tap("Title")
        assertEquals(SortOrder.TITLE, model.sortOrder(Page.Playlist(mix)))
        tap("Sort")
        tap("Reorder")
        assertEquals(SortOrder.DEFAULT, model.sortOrder(Page.Playlist(mix)))
        await("Move Title one, place 1")
        await("Done")

        // A tap plays nothing, and a finger on the song itself moves nothing.
        tap("Title two")
        assertNull(playback.state.value.currentTrack)
        val row = rowHeight()
        drag("Title one") { it.y + 2 * row }
        assertEquals(listOf("one", "two", "three", "four"), songsOf(mix))

        drag("Move Title one, place 1") { it.y + 2.2f * row }
        assertEquals(listOf("two", "three", "one", "four"), songsOf(mix))
        await("Move Title one, place 3")
        drag("Move Title four, place 4") { it.y - 10 * row }
        assertEquals(listOf("four", "two", "three", "one"), songsOf(mix))
        await("Move Title four, place 1")

        back()
        assertFalse(has("Done"))
        assertTrue(has("Title four"))
    }

    @Test
    fun aFilterAnotherOrderOrPageEndsReordering() {
        mix("one", "two", "three")
        launch()
        openMix()
        fun start() {
            tap("Sort")
            tap("Reorder")
            assertTrue(model.reordering)
        }
        start()
        tap("Filter")
        type("Filter", "two")
        assertFalse(model.reordering)
        // The order and all songs come back, with the song still in view.
        tap("More", nth = 1)
        tap("Reorder")
        await("Move Title two, place 2")
        await("Title three")
        tap("Sort")
        tap("Album")
        assertFalse(model.reordering)
        start()
        tap("Select")
        assertFalse(model.reordering)
        tap("Close")
        start()
        openPage("Favorites")
        assertFalse(model.reordering)
    }

    @Test
    fun theListScrollsWhenASongIsHeldAtItsEdge() {
        val ids = (1..40).map { "s$it" }.toTypedArray()
        val mix = mix(*ids)
        launch()
        openPage("Mix")
        await("Title s1")
        tap("Sort")
        tap("Reorder")
        drag("Move Title s1, place 1", holdMs = 6_000L) { (activity.get().window.decorView.height - 30).toFloat() }
        assertEquals(ids.drop(1) + "s1", songsOf(mix))
        await("Move Title s1, place 40")
    }

    @Test
    fun aScreenReaderMovesSongsWithActions() {
        val mix = mix("one", "two", "three")
        launch()
        openMix()
        tap("Sort")
        tap("Reorder")
        fun actions(label: String) = await(label).node.config[SemanticsActions.CustomActions]
        assertEquals(listOf("Move down"), actions("Move Title one, place 1").map { it.label })
        assertEquals(listOf("Move up"), actions("Move Title three, place 3").map { it.label })
        actions("Move Title two, place 2").single { it.label == "Move up" }.action()
        settle()
        assertEquals(listOf("two", "one", "three"), songsOf(mix))
    }

    @Test
    fun theQueueCanBeReorderedWhileItPlays() {
        loadPaused(serverSongs("one", "two", "three"), index = 1)
        launch()
        openPage("Queue")
        await("Title three")
        tap("More")
        tap("Reorder")
        drag("Move Title one, place 1") { it.y + 2 * rowHeight() }
        val state = playback.state.value
        assertEquals(listOf("two", "three", "one"), state.queue.map { it.id })
        assertEquals("two", state.currentTrack?.id)
        assertEquals(0, state.currentIndex)
    }

    @Test
    fun playlistsMoveInTheMenu() {
        runBlocking { listOf("Red", "Green", "Blue").forEach { app.repository.createPlaylist(it).getOrThrow() } }
        launch()
        tap("Menu")
        tap("Reorder playlists")
        val row = await("Move Green, place 2").node.boundsInWindow.top - await("Move Red, place 1").node.boundsInWindow.top
        drag("Move Red, place 1") { it.y + 2 * row }
        assertEquals(listOf("Green", "Blue", "Red"), runBlocking { dao.getPlaylists().sortedBy { it.sortOrder }.map { it.name } })
        await("Move Red, place 3")
        tap("Done")
        assertFalse(nodes().any { it.text.startsWith("Move ") })
        tap("Reorder playlists")
        back()
        tap("Menu")
        await("Reorder playlists")
    }

    @Test
    fun everyListKeepsItsOrderAfterARestart() {
        val mix = mix("one", "two", "three")
        launch()
        openMix()
        tap("Sort")
        tap("Length")
        openPage("All songs")
        tap("Sort")
        tap("Title")
        relaunch()
        assertEquals(SortOrder.LENGTH, model.sortOrder(Page.Playlist(mix)))
        assertEquals(SortOrder.TITLE, model.sortOrder(Page.Fixed.ALL))
        tap("Sort")
        tap("Artist")
        assertEquals(setOf("playlist:$mix"), app.repository.prefs.sortOrders.keys)
        app.repository.prefs.sortOrders = mapOf("all" to "COLOR")
        relaunch()
        assertEquals(SortOrder.ARTIST, model.sortOrder(Page.Fixed.ALL))
    }
}
