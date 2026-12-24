package app.onritsu.android.player

import android.app.Application
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import app.onritsu.android.data.db.CoverCacheEntity
import app.onritsu.android.rpc.DiscordPresence
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import org.robolectric.Shadows.shadowOf
import java.util.Collections

class DiscordCoverTest : PlayerHarness() {
    /** Every status that reached Discord, null for a cleared one. */
    private val shown = Collections.synchronizedList(mutableListOf<JSONObject?>())

    private inner class Connection : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            data.enforceInterface("$RPC.IDiscordRpcConnection")
            shown += JSONObject(data.readString()!!).getJSONObject("args").optJSONObject("activity")
            reply!!.writeNoException()
            return true
        }
    }

    private inner class Discord : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            data.enforceInterface(SERVICE)
            assertEquals(DiscordPresence.APP_ID, data.readLong())
            reply!!.writeNoException()
            reply.writeStrongBinder(Connection() as IBinder)
            return true
        }
    }

    private fun installDiscord() {
        val name = ComponentName("com.discord", "com.discord.Rpc")
        shadowOf(app.packageManager).run {
            addServiceIfNotPresent(name)
            addIntentFilterForService(name, IntentFilter(SERVICE))
        }
        shadowOf(app as Application)
            .setComponentNameAndServiceForBindServiceForIntent(Intent(SERVICE).setPackage("com.discord"), name, Discord())
    }

    private fun covers() = synchronized(shown) { shown.map { it?.getJSONObject("assets")?.getString("large_image") } }

    @Test
    fun discordGetsTheServersLinkOrTheFoundCoverOrTheAsset() {
        installDiscord()
        // The simulated speaker is fast, and a song that ended clears the status.
        while (playback.state.value.repeatMode != RepeatMode.ONE) playback.cycleRepeat()
        app.repository.prefs.discordRpcEnabled = true
        val (own, found) = songs("own", "found")
        val foundLink = "https://covers.example.com/found.jpg"
        runBlocking { app.repository.dao.cacheCover(CoverCacheEntity("song\n${found.artist}\n${found.title}\n", foundLink, 0L)) }

        playback.playList(listOf(own.copy(publicCoverUrl = "https://covers.example.com/own.jpg"), found))
        waitFor("the server's link") { covers().lastOrNull() == "https://covers.example.com/own.jpg" }

        playback.playList(listOf(found))
        waitFor("the asset") { shown.last()?.getString("details") == "Title found" }
        repeat(20) { advance(20) }
        assertEquals("music", covers().last())

        app.repository.prefs.discordCovers = true
        playback.onDiscordRpcSettingsChanged()
        waitFor("the found cover") { covers().last() == foundLink }

        app.repository.prefs.discordCovers = false
        playback.onDiscordRpcSettingsChanged()
        waitFor("the asset again") { covers().last() == "music" }

        playback.togglePlayPause()
        waitFor("a cleared status") { shown.last() == null }

        playback.togglePlayPause()
        waitFor("the status again") { shown.last() != null }
        playback.clearQueue()
        waitFor("a cleared status") { shown.last() == null }
    }

    private companion object {
        const val RPC = "com.discord.socialsdk.rpc"
        const val SERVICE = "$RPC.IDiscordRpcService"
    }
}
