package app.onritsu.android.rpc

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import app.onritsu.android.BuildConfig
import app.onritsu.android.data.db.TrackEntity
import org.json.JSONObject

/**
 * Sends Discord "Listening to Onritsu" Rich Presence directly through the Discord Android app's
 * local RPC binder service (`com.discord.socialsdk.rpc.IDiscordRpcService`), with zero
 * proprietary SDK dependency.
 *
 * Quiet no-op if Discord is not installed or RPC is disabled in Settings.
 */
@SuppressLint("StaticFieldLeak") // boundContext is only ever the application context.
object DiscordPresence {
    private const val DISCORD_PKG = "com.discord"
    private const val SVC = "com.discord.socialsdk.rpc.IDiscordRpcService"
    private const val CONN = "com.discord.socialsdk.rpc.IDiscordRpcConnection"
    private const val CB = "com.discord.socialsdk.rpc.IDiscordRpcCallback"
    private const val APP_NAME = "Onritsu"
    private const val FALLBACK_ART = "music"

    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private val lock = Object()
    private val clearSentinel = Any()
    private var pending: Any? = null
    private var working = false
    private var bound = false
    private var boundContext: Context? = null
    private var service: IBinder? = null
    private var conn: IBinder? = null
    private var connAppId = 0L
    private var nonce = 0

    internal data class Wish(
        val appId: Long,
        val title: String,
        val artist: String,
        val album: String?,
        val coverUrl: String?,
        val durationMs: Long,
        val positionMs: Long,
        val speed: Float,
        val atMs: Long = System.currentTimeMillis(),
    )

    private val callback = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code == INTERFACE_TRANSACTION) {
                reply?.writeString(CB)
                return true
            }
            if (code == 1 || code == 2) {
                data.enforceInterface(CB)
                if (code == 2) {
                    synchronized(lock) { conn = null }
                }
                reply?.writeNoException()
                return true
            }
            return false
        }
    }.apply { attachInterface(null, CB) }

    private val connectionCallbacks = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            synchronized(lock) {
                service = binder
                lock.notifyAll()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            val ctx = synchronized(lock) {
                service = null
                conn = null
                bound = false
                val previous = boundContext
                boundContext = null
                previous
            }
            if (ctx != null) runCatching { ctx.unbindService(this) }
        }
    }

    /** Whether [show] would reach Discord. */
    fun isAvailable(context: Context, appIdRaw: String): Boolean =
        resolveAppId(appIdRaw, BuildConfig.DISCORD_APP_ID) != null && isInstalled(context)

    /** [coverUrl] must be public, because Discord's servers load it. */
    fun show(
        context: Context,
        appIdRaw: String,
        track: TrackEntity,
        coverUrl: String?,
        positionMs: Long,
        speed: Float,
    ) {
        val appId = resolveAppId(appIdRaw, BuildConfig.DISCORD_APP_ID) ?: return
        submit(
            context,
            Wish(
                appId = appId,
                title = track.title,
                artist = track.artist,
                album = track.album,
                coverUrl = coverUrl,
                durationMs = track.durationMs,
                positionMs = positionMs,
                speed = speed.takeIf { it > 0f } ?: 1f,
            ),
        )
    }

    fun clear(context: Context) {
        // Nothing to clear, so there is no need to start a thread on every pause.
        if (synchronized(lock) { conn == null && !working }) return
        submit(context, clearSentinel)
    }

    /** The ID from Settings wins over the one built into the app. Null turns presence off. */
    internal fun resolveAppId(override: String, builtIn: String): Long? =
        (override.trim().ifEmpty { builtIn.trim() }).toLongOrNull()

    private fun serviceIntent() = Intent(SVC).setPackage(DISCORD_PKG)

    private fun isInstalled(context: Context) = context.packageManager.resolveService(serviceIntent(), 0) != null

    private fun submit(context: Context, wish: Any) {
        val appCtx = context.applicationContext
        synchronized(lock) {
            pending = wish
            if (working) return
            working = true
        }
        Thread {
            while (true) {
                val next: Any? = synchronized(lock) {
                    val w = pending
                    pending = null
                    if (w == null) working = false
                    w
                }
                if (next == null) return@Thread
                try {
                    deliver(appCtx, next)
                } catch (_: Exception) {
                    val ctx = synchronized(lock) {
                        conn = null
                        service = null
                        bound = false
                        val previous = boundContext
                        boundContext = null
                        previous
                    }
                    if (ctx != null) runCatching { ctx.unbindService(connectionCallbacks) }
                }
            }
        }.start()
    }

    private fun deliver(appCtx: Context, wish: Any) {
        if (wish === clearSentinel) {
            val c = synchronized(lock) { conn }
            if (c != null) sendFrame(c, buildFrame(null))
            return
        }
        val w = wish as Wish
        val c = ensureConnection(appCtx, w.appId) ?: return
        sendFrame(c, buildFrame(buildActivity(w)))
    }

    private fun ensureConnection(appCtx: Context, appId: Long): IBinder? {
        val svc: IBinder? = synchronized(lock) {
            val existing = conn
            if (existing != null && existing.isBinderAlive && connAppId == appId) return existing
            conn = null
            if (!bound) {
                if (!isInstalled(appCtx)) return null
                bound = appCtx.bindService(serviceIntent(), connectionCallbacks, Context.BIND_AUTO_CREATE)
                if (!bound) return null
                boundContext = appCtx
            }
            val deadline = System.currentTimeMillis() + 5_000L
            while (service == null && System.currentTimeMillis() < deadline) {
                lock.wait(500L)
            }
            service
        }
        if (svc == null) return null

        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(SVC)
            data.writeLong(appId)
            data.writeString("1")
            data.writeStrongBinder(callback)
            svc.transact(1, data, reply, 0)
            reply.readException()
            val c = reply.readStrongBinder()
            synchronized(lock) {
                conn = c
                connAppId = appId
            }
            c
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun sendFrame(connBinder: IBinder, frame: JSONObject) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(CONN)
            data.writeString(frame.toString())
            connBinder.transact(1, data, reply, 0)
            reply.readException()
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    private fun buildFrame(activity: JSONObject?): JSONObject {
        val args = JSONObject().put("pid", Process.myPid())
        if (activity != null) args.put("activity", activity)
        return JSONObject()
            .put("cmd", "SET_ACTIVITY")
            .put("args", args)
            .put("nonce", (++nonce).toString())
    }

    internal fun buildActivity(w: Wish): JSONObject {
        val start = w.atMs - (w.positionMs / w.speed).toLong()
        val activity = JSONObject()
            .put("name", APP_NAME)
            .put("type", 2) // Listening
            .put("status_display_type", 2) // The song in the member list
            .put("details", clampDiscordText(w.title, "Unknown track"))
            .put("state", clampDiscordText(w.artist, "Unknown artist"))

        if (w.durationMs > 0L) {
            val end = start + (w.durationMs / w.speed).toLong()
            activity.put("timestamps", JSONObject().put("start", start).put("end", end))
        }

        val assets = JSONObject()
            .put("large_image", w.coverUrl ?: FALLBACK_ART)
            .put("large_text", clampDiscordText(w.album?.takeIf { it.isNotBlank() } ?: w.title, APP_NAME))
        activity.put("assets", assets)
        return activity
    }

    private fun clampDiscordText(raw: String?, fallback: String): String {
        var text = raw?.trim().orEmpty()
        if (text.isEmpty()) text = fallback
        if (text.length < 2) text += "\u2800"
        return if (text.length > 128) text.substring(0, 128) else text
    }
}
