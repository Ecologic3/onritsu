package app.onritsu.android.data

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import app.onritsu.android.BuildConfig
import app.onritsu.android.UpdateReceiver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import okio.HashingSink
import okio.buffer
import okio.sink
import java.io.File
import java.io.IOException

/**
 * New versions of the app, for builds that no store updates. Those have the address of the latest
 * release in [BuildConfig.UPDATES_FROM], in the form of the GitHub API. Test versions have the one
 * of a list with the newest first, as the latest release is never a test version. Others have none of this.
 */
class AppUpdates(
    private val context: Context,
    private val client: OkHttpClient,
    private val prefs: Prefs,
    private val feed: String,
    private val running: String = BuildConfig.VERSION_NAME,
) {
    @Serializable
    private data class Release(@SerialName("tag_name") val tag: String, val assets: List<Asset>)

    @Serializable
    private data class Asset(val name: String, @SerialName("browser_download_url") val url: String)

    private val json = Json { ignoreUnknownKeys = true }
    private val mutex = Mutex()

    private val _available = MutableStateFlow<String?>(null)

    /** A newer version. */
    val available: StateFlow<String?> = _available.asStateFlow()

    private val _isDownloading = MutableStateFlow(false)
    val isDownloading: StateFlow<Boolean> = _isDownloading.asStateFlow()

    private fun file(version: String) = File(context.cacheDir, "update-$version.apk")

    /** Its file is there, and Android asks before it installs it: always up to Android 11, later until the user has allowed it once. */
    fun needsUser(version: String): Boolean {
        val isAsked = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !context.packageManager.canRequestPackageInstalls() ||
            prefs.updateToConfirm == version
        return isAsked && file(version).exists()
    }

    /** "Later" is an answer for three days. */
    fun mayAsk(version: String, now: Long = System.currentTimeMillis()): Boolean =
        needsUser(version) && (prefs.offeredUpdate != version || now - prefs.offeredUpdateAt !in 0L until ASK_AGAIN_MS)

    /** Returns a newer version, with its file if [download] is set. */
    suspend fun look(download: Boolean): String? = mutex.withLock {
        withContext(Dispatchers.IO) {
            val answer = get(feed) { it.string() }.trim()
            val release = json.decodeFromString<List<Release>>(if (answer.startsWith("[")) answer else "[$answer]").firstOrNull()
                ?: return@withContext null
            val version = release.tag.removePrefix("v").takeIf { isNewer(it, running) }
            _available.value = version
            val old = context.cacheDir.listFiles { file -> file.name.startsWith("update-") && (version == null || file != file(version)) }
            old.orEmpty().forEach { it.delete() }
            if (version != null && download && !file(version).exists()) download(release, version)
            version
        }
    }

    private fun download(release: Release, version: String) {
        val app = release.assets.firstOrNull { it.name.endsWith(".apk") } ?: throw IOException("Release without an app")
        val sums = release.assets.firstOrNull { it.name == "SHA256SUMS" } ?: throw IOException("Release without checksums")
        val expected = get(sums.url) { it.string() }.lineSequence()
            .map { it.split("  ", limit = 2) }
            .firstOrNull { it.size == 2 && it[1] == app.name }?.first()
        val part = File(context.cacheDir, "update-part")
        _isDownloading.value = true
        try {
            val sum = get(app.url) { body ->
                HashingSink.sha256(part.sink()).use { sink ->
                    sink.buffer().use { it.writeAll(body.source()) }
                    sink.hash.hex()
                }
            }
            if (sum != expected) throw IOException("Download damaged")
            if (!part.renameTo(file(version))) throw IOException("Could not be saved")
        } finally {
            part.delete()
            _isDownloading.value = false
        }
    }

    private fun <T> get(url: String, read: (ResponseBody) -> T): T =
        client.newCall(Request.Builder().url(url).build()).execute().use { answer ->
            if (!answer.isSuccessful) throw IOException("HTTP ${answer.code}")
            read(answer.body ?: throw IOException("Empty answer"))
        }

    /** Installs a downloaded version, which ends the app. With [ask] Android shows its dialog, otherwise it happens unseen where Android allows it. */
    suspend fun install(version: String, ask: Boolean) = withContext(Dispatchers.IO) {
        val installer = context.packageManager.packageInstaller
        installer.mySessions.forEach { runCatching { installer.abandonSession(it.sessionId) } }
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(
                    if (ask) PackageInstaller.SessionParams.USER_ACTION_REQUIRED else PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED,
                )
            }
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            val apk = file(version)
            session.openWrite("app", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val result = Intent(context, UpdateReceiver::class.java).putExtra(UpdateReceiver.EXTRA_VERSION, version).putExtra(UpdateReceiver.EXTRA_ASK, ask)
            // Android adds the outcome to it.
            val mutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            session.commit(PendingIntent.getBroadcast(context, id, result, PendingIntent.FLAG_UPDATE_CURRENT or mutable).intentSender)
        }
    }

    companion object {
        internal const val ASK_AGAIN_MS = 3L * 24L * 60L * 60L * 1000L
        private val STAGES = listOf("alpha", "beta", "rc")
        private val VERSION = Regex("""(\d{1,4})\.(\d{1,4})\.(\d{1,4})(?:-(alpha|beta|rc)\.(\d{1,4}))?""")

        /** Compares versions the way `scripts/release-version.py` writes them. */
        fun isNewer(version: String, than: String): Boolean {
            val new = order(version) ?: return false
            val old = order(than) ?: return false
            return new.zip(old).firstOrNull { (a, b) -> a != b }?.let { (a, b) -> a > b } ?: false
        }

        private fun order(version: String): List<Int>? {
            val (major, minor, patch, stage, number) = VERSION.matchEntire(version)?.destructured ?: return null
            val last = if (stage.isEmpty()) listOf(STAGES.size, 0) else listOf(STAGES.indexOf(stage), number.toInt())
            return listOf(major, minor, patch).map { it.toInt() } + last
        }
    }
}
