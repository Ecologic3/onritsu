package app.onritsu.android.data

import android.app.Application
import android.content.Context
import androidx.room.Room
import app.onritsu.android.data.api.OnritsuApiClient
import app.onritsu.android.data.db.OnritsuDatabase
import app.onritsu.android.data.db.TrackEntity
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.ConnectException
import java.util.Collections

/** Base of tests that need Android's own SQLite, files or content resolver. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
abstract class AndroidDataTest {
    val context: Context get() = RuntimeEnvironment.getApplication()

    fun inMemoryDatabase(): OnritsuDatabase =
        Room.inMemoryDatabaseBuilder(context, OnritsuDatabase::class.java).allowMainThreadQueries().build()
}

fun localTrack(
    id: String,
    title: String = id,
    artist: String = "Artist",
    album: String? = null,
    relPath: String = "$id.mp3",
    durationMs: Long = 180_000L,
    size: Long = 1_000L,
) = TrackEntity(
    id = id,
    source = "local",
    localUri = "content://media/external/audio/media/$id",
    relPath = relPath,
    format = relPath.substringAfterLast('.'),
    durationMs = durationMs,
    title = title,
    artist = artist,
    album = album,
    fileSize = size,
    fileModifiedAt = 1_000L,
)

/** A small in-memory server behind the real [OnritsuApiClient]. */
class FakeServer : Interceptor {
    data class Track(
        val id: String,
        val title: String = id,
        val size: Long = 100L,
        val coverHash: String? = null,
        val playCount: Int = 0,
        val publicCoverUrl: String? = null,
        val artist: String = "Artist",
        val album: String? = null,
        val durationMs: Long = 1000L,
    )

    class Playlist(var name: String, val tracks: MutableList<String> = mutableListOf())

    val tracks = LinkedHashMap<String, Track>()

    /** Newest first. */
    val favorites = mutableListOf<String>()
    val playlists = LinkedHashMap<String, Playlist>()
    val requests: MutableList<String> = Collections.synchronizedList(mutableListOf())
    var token: String? = "token"
    var reachable = true

    /** Where the server is. Null: everywhere. */
    var host: String? = null
    var serverId = "server-1"
    var contentType = "application/json"
    var apiVersion = OnritsuApiClient.API_VERSION
    var minAppApiVersion = OnritsuApiClient.API_VERSION

    /** The bodies of `POST /plays`. */
    val plays: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** The bodies of `POST /import`. */
    val imports: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** Ids of songs that an import left open. */
    val wanted: MutableList<String> = Collections.synchronizedList(mutableListOf())

    /** The bodies of `PATCH /tracks/x`. */
    val patches: MutableList<String> = Collections.synchronizedList(mutableListOf())

    @Volatile
    var uploads = 0

    /** The bodies of uploads. */
    val uploaded: MutableList<String> = Collections.synchronizedList(mutableListOf())
    var isLibraryOwn = true

    /** Ids that exist but are left out of the listing. */
    val unlisted = HashSet<String>()

    /** Runs before a request is answered; the path includes the method, as in "GET /tracks". */
    var onRequest: (String) -> Unit = {}

    /** Overrides the answer when it returns a status and body. */
    var answer: (String) -> Pair<Int, String>? = { null }
    private var nextPlaylist = 1

    val clientBuilder: OkHttpClient.Builder get() = OkHttpClient.Builder().addInterceptor(this)

    var unauthorized = 0
    val api = OnritsuApiClient(
        serverUrlProvider = { "http://server" },
        tokenProvider = { token },
        onUnauthorized = { unauthorized++ },
        clientBuilder = clientBuilder,
    )

    override fun intercept(chain: Interceptor.Chain): Response {
        if (chain.call().isCanceled()) throw IOException("Canceled")
        val request = chain.request()
        val path = request.url.encodedPath.removePrefix("/api/v1")
        val key = "${request.method} $path"
        requests += key
        onRequest(key)
        if (!reachable) throw IOException("unreachable")
        if (host != null && request.url.host != host) throw ConnectException("nobody there")
        val (code, body) = answer(key) ?: respond(request, path)
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("")
            .body(body.toResponseBody(contentType.toMediaType()))
            .build()
    }

    private fun respond(request: Request, path: String): Pair<Int, String> {
        val body = Buffer().also { request.body?.writeTo(it) }.readUtf8()
        val parts = path.trim('/').split('/')
        val ids = Regex(""""track_ids":\[(.*?)]""").find(body)?.groupValues?.get(1)
            ?.split(',')?.map { it.trim('"') }?.filter { it.isNotEmpty() }.orEmpty()
        val name = Regex(""""name":"(.*?)"""").find(body)?.groupValues?.get(1).orEmpty()
        return when {
            path == "/health" -> 200 to """{"status":"ok","name":"onritsu","version":"0","api_version":$apiVersion,
                "min_app_api_version":$minAppApiVersion,"server_id":"$serverId","setup_required":false}"""
            path == "/auth/login" -> {
                val user = Regex(""""username":"(.*?)"""").find(body)!!.groupValues[1]
                200 to """{"user":{"id":"u","username":"$user","role":"admin"},"token":"ons_$user"}"""
            }
            path == "/auth/me" -> 200 to """{"user":{"id":"u","username":"user","role":"admin"}}"""
            parts[0] == "auth" -> 200 to "{}"
            parts.last() == "upload" -> uploaded.add(body).let { upload(Regex("""filename="(.*?)"""").find(body)!!.groupValues[1]) }
            path == "/libraries" ->
                200 to """{"libraries":[{"id":"lib","name":"Music","root_path":"/m","available":true,"can_manage":true,
                    "owner_user_id":"${if (isLibraryOwn) "u" else "other"}"}]}"""
            path == "/tracks" -> {
                val offset = request.url.queryParameter("offset")!!.toInt()
                val limit = request.url.queryParameter("limit")!!.toInt()
                val page = tracks.values.filter { it.id !in unlisted }.drop(offset).take(limit)
                200 to """{"tracks":[${page.joinToString(",") { json(it) }}],"count":${page.size}}"""
            }
            path == "/smart-playlists/favorites" ->
                200 to """{"tracks":[${favorites.mapNotNull { tracks[it] }.joinToString(",") { json(it) }}]}"""
            parts[0] == "favorites" -> {
                favorites.remove(parts[1])
                if (request.method == "POST") favorites.add(0, parts[1])
                200 to "{}"
            }
            request.method == "PATCH" && parts[0] == "tracks" -> tracks[parts[1]]?.let { old ->
                fun field(name: String) = Regex("\"$name\":\"(.*?)\"").find(body)?.groupValues?.get(1)
                patches += body
                val new = old.copy(title = field("title")!!, artist = field("artist")!!, album = field("album"))
                tracks[old.id] = new
                200 to json(new)
            } ?: NOT_FOUND
            parts[0] == "tracks" && parts.size == 2 -> tracks[parts[1]]?.let { 200 to json(it) } ?: NOT_FOUND
            parts[0] == "tracks" && parts[2] == "file" ->
                tracks[parts[1]]?.let { 200 to "x".repeat(it.size.toInt()) } ?: NOT_FOUND
            parts[0] == "tracks" && parts[2] == "cover" -> 200 to "cover-${tracks[parts[1]]?.coverHash}"
            path == "/import" -> {
                imports += body
                200 to """{"playlists":1,"songs":{"matched":1,"total":3},"plays":{"matched":0,"total":0}}"""
            }
            path == "/wanted-songs" -> 200 to """{"songs":[${wanted.joinToString(",") { """{"id":"$it","title":"$it","artist":"Artist"}""" }}]}"""
            parts[0] == "wanted-songs" -> if (wanted.remove(parts[1])) 200 to "{}" else NOT_FOUND
            path == "/plays" -> {
                plays += body
                200 to "{}"
            }
            path == "/playlists" && request.method == "GET" ->
                200 to """{"playlists":[${playlists.keys.joinToString(",") { playlistJson(it) }}]}"""
            path == "/playlists" -> {
                val id = "p${nextPlaylist++}"
                playlists[id] = Playlist(name)
                201 to """{"playlist":${playlistJson(id)}}"""
            }
            path == "/playlists/order" -> {
                val order = Regex(""""ids":\[(.*?)]""").find(body)!!.groupValues[1].split(',').map { it.trim('"') }
                val old = LinkedHashMap(playlists)
                playlists.clear()
                (order.filter { it in old } + old.keys).forEach { playlists[it] = old[it]!! }
                200 to "{}"
            }
            parts[0] == "playlists" -> playlistRequest(request.method, parts, ids, name)
            else -> 404 to """{"error":"no fake for $path"}"""
        }
    }

    @Synchronized
    private fun upload(name: String): Pair<Int, String> = when {
        name.startsWith("known") -> 200 to """{"uploaded":[],"duplicates":["$name"],"failed":[]}"""
        name.startsWith("bad") -> 422 to """{"error":"no_valid_audio","uploaded":[],"duplicates":[],"failed":["$name"],
            "failed_details":[{"name":"$name","error":"unreadable_audio"}]}"""
        else -> {
            uploads++
            201 to """{"uploaded":["$name"],"duplicates":[],"failed":[]}"""
        }
    }

    private fun playlistRequest(method: String, parts: List<String>, ids: List<String>, name: String): Pair<Int, String> {
        val id = parts[1]
        val playlist = playlists[id] ?: return NOT_FOUND
        when {
            parts.size == 2 && method == "GET" -> return 200 to """{"playlist":${playlistJson(id)},"tracks":[${
                playlist.tracks.mapNotNull { tracks[it] }.joinToString(",") { json(it) }
            }]}"""
            parts.size == 2 && method == "PATCH" -> playlist.name = name
            parts.size == 2 && method == "DELETE" -> playlists.remove(id)
            method == "POST" -> playlist.tracks += ids.filter { it !in playlist.tracks }
            method == "DELETE" -> playlist.tracks -= ids.toSet()
            method == "PUT" -> {
                playlist.tracks.clear()
                playlist.tracks += ids
            }
        }
        return 200 to "{}"
    }

    private fun playlistJson(id: String) =
        """{"id":"$id","name":"${playlists[id]!!.name}","track_count":${playlists[id]!!.tracks.size}}"""

    private fun json(t: Track) =
        """{"id":"${t.id}","library_id":"lib","rel_path":"${t.id}.opus","file_size":${t.size},"format":"opus",
        "duration_ms":${t.durationMs},"title":"${t.title}","artist":"${t.artist}",
        "album":${t.album?.let { "\"$it\"" }},"has_cover":${t.coverHash != null},
        "cover_hash":${t.coverHash?.let { "\"$it\"" }},"public_cover_url":${t.publicCoverUrl?.let { "\"$it\"" }},"is_favorite":${t.id in favorites},"play_count":${t.playCount}}"""

    private companion object {
        val NOT_FOUND = 404 to """{"error":"not_found"}"""
    }
}
