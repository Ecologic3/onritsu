package app.onritsu.android.data.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

class OnritsuApiClient(
    private val serverUrlProvider: () -> String,
    private val tokenProvider: () -> String?,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = true
    }

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val orig = chain.request()
            val token = tokenProvider()?.takeIf { it.isNotBlank() }
            val req = if (token != null && orig.header("Authorization") == null) {
                orig.newBuilder().header("Authorization", "Bearer $token").build()
            } else {
                orig
            }
            chain.proceed(req)
        }
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun baseUrl(): String = serverUrlProvider().trim().trimEnd('/')

    fun isConfigured(): Boolean = baseUrl().isNotBlank() && !tokenProvider().isNullOrBlank()

    fun streamUrl(remoteTrackId: String, quality: String = "original"): String {
        val base = "${baseUrl()}/api/v1/tracks/$remoteTrackId/stream"
        return if (quality == "original") base else "$base?quality=$quality"
    }

    fun fileUrl(remoteTrackId: String): String = "${baseUrl()}/api/v1/tracks/$remoteTrackId/file"

    fun coverUrl(remoteTrackId: String, size: Int = 512): String =
        "${baseUrl()}/api/v1/tracks/$remoteTrackId/cover?size=$size"

    private suspend inline fun <reified T> executeJson(request: Request): T = withContext(Dispatchers.IO) {
        httpClient.newCall(request).execute().use { res ->
            val body = res.body?.string().orEmpty()
            if (!res.isSuccessful) {
                throw IOException("HTTP ${res.code}: ${body.take(240)}")
            }
            json.decodeFromString<T>(body)
        }
    }

    private suspend fun executeUnit(request: Request) = withContext(Dispatchers.IO) {
        httpClient.newCall(request).execute().use { res ->
            if (!res.isSuccessful) {
                val body = res.body?.string().orEmpty()
                throw IOException("HTTP ${res.code}: ${body.take(240)}")
            }
        }
    }

    suspend fun health(serverUrl: String): HealthDto {
        val clean = serverUrl.trim().trimEnd('/')
        val req = Request.Builder().url("$clean/api/v1/health").get().build()
        return executeJson(req)
    }

    suspend fun login(serverUrl: String, username: String, password: String): LoginResponseDto {
        val clean = serverUrl.trim().trimEnd('/')
        val payload = buildJsonObject {
            put("username", username)
            put("password", password)
            put("mode", "bearer")
        }.toString()
        val req = Request.Builder()
            .url("$clean/api/v1/auth/login")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        return executeJson(req)
    }

    suspend fun me(): MeResponseDto {
        val req = Request.Builder().url("${baseUrl()}/api/v1/auth/me").get().build()
        return executeJson(req)
    }

    suspend fun tracks(): TracksResponseDto {
        val req = Request.Builder().url("${baseUrl()}/api/v1/tracks").get().build()
        return executeJson(req)
    }

    suspend fun patchTrack(remoteTrackId: String, patch: TrackPatchDto): RemoteTrackDto {
        val payload = json.encodeToString(patch)
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/tracks/$remoteTrackId")
            .patch(payload.toRequestBody(jsonMedia))
            .build()
        return executeJson(req)
    }

    suspend fun playlists(): PlaylistsResponseDto {
        val req = Request.Builder().url("${baseUrl()}/api/v1/playlists").get().build()
        return executeJson(req)
    }

    suspend fun getPlaylist(playlistId: String): PlaylistDetailDto {
        val req = Request.Builder().url("${baseUrl()}/api/v1/playlists/$playlistId").get().build()
        return executeJson(req)
    }

    suspend fun createPlaylist(name: String): RemotePlaylistDto {
        val payload = buildJsonObject { put("name", name) }.toString()
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/playlists")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        return executeJson<CreatePlaylistResponseDto>(req).playlist
    }

    suspend fun appendPlaylistTracks(playlistId: String, trackIds: List<String>) {
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/playlists/$playlistId/tracks")
            .post(json.encodeToString(PlaylistTrackIdsBodyDto(trackIds)).toRequestBody(jsonMedia))
            .build()
        executeUnit(req)
    }

    suspend fun deletePlaylist(playlistId: String) {
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/playlists/$playlistId")
            .delete()
            .build()
        executeUnit(req)
    }

    suspend fun setFavorite(remoteTrackId: String, favorite: Boolean) {
        val builder = Request.Builder().url("${baseUrl()}/api/v1/favorites/$remoteTrackId")
        val req = if (favorite) builder.post("".toRequestBody(null)).build() else builder.delete().build()
        executeUnit(req)
    }

    suspend fun waveform(remoteTrackId: String): List<Float> {
        val req = Request.Builder().url("${baseUrl()}/api/v1/tracks/$remoteTrackId/waveform").get().build()
        return executeJson<WaveformResponseDto>(req).peaks
    }

    suspend fun lyrics(remoteTrackId: String, allowLrclib: Boolean): LyricsResponseDto {
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/tracks/$remoteTrackId/lyrics?allow_lrclib=$allowLrclib")
            .get()
            .build()
        return executeJson(req)
    }

    suspend fun recordPlays(plays: List<PlayEventUploadDto>) {
        if (plays.isEmpty()) return
        val payload = json.encodeToString(RecordPlaysBodyDto(plays))
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/plays")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        executeUnit(req)
    }

    suspend fun postNowPlaying(body: NowPlayingBodyDto) {
        val payload = json.encodeToString(body)
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/now-playing")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        executeUnit(req)
    }

    suspend fun stats(range: String): StatsResponseDto {
        val req = Request.Builder().url("${baseUrl()}/api/v1/stats?range=$range").get().build()
        return executeJson(req)
    }

    suspend fun downloadFile(url: String, destFile: File) = withContext(Dispatchers.IO) {
        destFile.parentFile?.mkdirs()
        val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
        val req = Request.Builder().url(url).get().build()
        httpClient.newCall(req).execute().use { res ->
            if (!res.isSuccessful) throw IOException("Download HTTP ${res.code}")
            val body = res.body ?: throw IOException("Empty download body")
            tmp.outputStream().use { out -> body.byteStream().copyTo(out) }
        }
        if (!tmp.renameTo(destFile)) {
            tmp.copyTo(destFile, overwrite = true)
            tmp.delete()
        }
    }
}
