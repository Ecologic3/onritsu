package app.onritsu.android.data.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

class ApiHttpException(val statusCode: Int, message: String) : IOException(message)

class OnritsuApiClient(
    private val serverUrlProvider: () -> String,
    private val tokenProvider: () -> String?,
    private val onUnauthorized: (() -> Unit)? = null,
) {
    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val orig = chain.request()
            val noAuth = orig.header(NO_AUTH_HEADER) != null
            val builder = orig.newBuilder().removeHeader(NO_AUTH_HEADER)
            val configuredBase = baseUrl().toHttpUrlOrNull()
            val sameOrigin = configuredBase != null &&
                orig.url.scheme == configuredBase.scheme &&
                orig.url.host.equals(configuredBase.host, ignoreCase = true) &&
                orig.url.port == configuredBase.port

            val token = tokenProvider()?.takeIf { it.isNotBlank() }
            if (!noAuth && sameOrigin && token != null && orig.header("Authorization") == null) {
                builder.header("Authorization", "Bearer $token")
            }
            chain.proceed(builder.build())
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

    private suspend inline fun <reified T> executeJson(request: Request, isAuthFlow: Boolean = false): T =
        withContext(Dispatchers.IO) {
            httpClient.newCall(request).execute().use { res ->
                val body = res.body?.string().orEmpty()
                if (!res.isSuccessful) {
                    if (res.code == 401 && !isAuthFlow) {
                        onUnauthorized?.invoke()
                    }
                    throw ApiHttpException(res.code, parseApiError(res.code, body))
                }
                json.decodeFromString<T>(body)
            }
        }

    private suspend fun executeUnit(request: Request, isAuthFlow: Boolean = false) =
        withContext(Dispatchers.IO) {
            httpClient.newCall(request).execute().use { res ->
                if (!res.isSuccessful) {
                    val body = res.body?.string().orEmpty()
                    if (res.code == 401 && !isAuthFlow) {
                        onUnauthorized?.invoke()
                    }
                    throw ApiHttpException(res.code, parseApiError(res.code, body))
                }
            }
        }

    suspend fun health(serverUrl: String): HealthDto {
        val clean = serverUrl.trim().trimEnd('/')
        val req = Request.Builder()
            .url("$clean/api/v1/health")
            .header(NO_AUTH_HEADER, "1")
            .get()
            .build()
        return executeJson(req, isAuthFlow = true)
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
            .header(NO_AUTH_HEADER, "1")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        return executeJson(req, isAuthFlow = true)
    }

    suspend fun register(
        serverUrl: String,
        inviteCode: String,
        username: String,
        password: String,
    ): LoginResponseDto {
        val clean = serverUrl.trim().trimEnd('/')
        val payload = buildJsonObject {
            put("invite_code", inviteCode.trim())
            put("username", username.trim())
            put("password", password)
            put("mode", "bearer")
        }.toString()
        val req = Request.Builder()
            .url("$clean/api/v1/auth/register")
            .header(NO_AUTH_HEADER, "1")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        return executeJson(req, isAuthFlow = true)
    }

    suspend fun logout() {
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/auth/logout")
            .post("".toRequestBody(null))
            .build()
        executeUnit(req, isAuthFlow = true)
    }

    suspend fun me(): MeResponseDto {
        val req = Request.Builder().url("${baseUrl()}/api/v1/auth/me").get().build()
        return executeJson(req)
    }

    suspend fun status(): ServerStatusDto {
        val req = Request.Builder().url("${baseUrl()}/api/v1/status").get().build()
        return executeJson(req)
    }

    suspend fun changePassword(currentPassword: String, newPassword: String) {
        val payload = buildJsonObject {
            put("current_password", currentPassword)
            put("new_password", newPassword)
            put("revoke_other_sessions", true)
        }.toString()
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/auth/change-password")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        executeUnit(req)
    }

    suspend fun libraries(): LibrariesResponseDto {
        val req = Request.Builder().url("${baseUrl()}/api/v1/libraries").get().build()
        return executeJson(req)
    }

    suspend fun scanLibrary(libraryId: String): ScanReportDto {
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/libraries/$libraryId/scan")
            .post("".toRequestBody(null))
            .build()
        return executeJson(req)
    }

    suspend fun tracks(limit: Int = 1000, offset: Int = 0): TracksResponseDto {
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/tracks?limit=$limit&offset=$offset")
            .get()
            .build()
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

    suspend fun renamePlaylist(playlistId: String, name: String) {
        val payload = buildJsonObject { put("name", name) }.toString()
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/playlists/$playlistId")
            .patch(payload.toRequestBody(jsonMedia))
            .build()
        executeUnit(req)
    }

    suspend fun reorderPlaylists(ids: List<String>) {
        val payload = buildJsonObject {
            putJsonArray("ids") { ids.forEach { add(it) } }
        }.toString()
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/playlists/order")
            .put(payload.toRequestBody(jsonMedia))
            .build()
        executeUnit(req)
    }

    suspend fun importM3u8(name: String, content: String): ImportM3u8ResponseDto {
        val payload = buildJsonObject {
            put("name", name)
            put("content", content)
        }.toString()
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/playlists/import-m3u8")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        return executeJson(req)
    }

    suspend fun appendPlaylistTracks(playlistId: String, trackIds: List<String>) {
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/playlists/$playlistId/tracks")
            .post(json.encodeToString(PlaylistTrackIdsBodyDto(trackIds)).toRequestBody(jsonMedia))
            .build()
        executeUnit(req)
    }

    suspend fun replacePlaylistTracks(playlistId: String, trackIds: List<String>) {
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/playlists/$playlistId/tracks")
            .put(json.encodeToString(PlaylistTrackIdsBodyDto(trackIds)).toRequestBody(jsonMedia))
            .build()
        executeUnit(req)
    }

    suspend fun removePlaylistTracks(playlistId: String, trackIds: List<String>) {
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/playlists/$playlistId/tracks")
            .delete(json.encodeToString(PlaylistTrackIdsBodyDto(trackIds)).toRequestBody(jsonMedia))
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

    suspend fun importers(): ImportersResponseDto {
        val req = Request.Builder().url("${baseUrl()}/api/v1/importers").get().build()
        return executeJson(req)
    }

    suspend fun createImporter(name: String, importerBaseUrl: String, sharedSecret: String?): ImporterSummaryDto {
        val payload = buildJsonObject {
            put("name", name.trim())
            put("base_url", importerBaseUrl.trim())
            if (!sharedSecret.isNullOrBlank()) put("shared_secret", sharedSecret.trim())
            put("enabled", true)
        }.toString()
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/importers")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        return executeJson<CreateImporterResponseDto>(req).importer
    }

    suspend fun deleteImporter(id: String) {
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/importers/$id")
            .delete()
            .build()
        executeUnit(req)
    }

    suspend fun importerSearch(importerId: String, query: String): ImporterSearchResponseDto {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/importers/$importerId/search?q=$encoded")
            .get()
            .build()
        return executeJson(req)
    }

    suspend fun importerTrigger(
        importerId: String,
        libraryId: String,
        itemId: String? = null,
        url: String? = null,
    ): ImporterTriggerResponseDto {
        val payload = buildJsonObject {
            if (!itemId.isNullOrBlank()) put("id", itemId)
            if (!url.isNullOrBlank()) put("url", url)
            put("library_id", libraryId)
        }.toString()
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/importers/$importerId/import")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        return executeJson(req)
    }

    suspend fun importerJobs(importerId: String): ImporterJobsResponseDto {
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/importers/$importerId/jobs")
            .get()
            .build()
        return executeJson(req)
    }

    suspend fun uploadFilesToLibrary(
        libraryId: String,
        files: List<Pair<String, File>>,
        subfolder: String = "",
    ): UploadResponseDto {
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
        if (subfolder.isNotBlank()) {
            multipart.addFormDataPart("subfolder", subfolder.trim())
        }
        val octet = "application/octet-stream".toMediaType()
        for ((name, file) in files) {
            multipart.addFormDataPart("file", name, file.asRequestBody(octet))
        }
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/libraries/$libraryId/upload")
            .post(multipart.build())
            .build()
        return executeJson(req)
    }

    suspend fun downloadFile(url: String, destFile: File) = withContext(Dispatchers.IO) {
        destFile.parentFile?.mkdirs()
        val tmp = File(destFile.parentFile, "${destFile.name}.${UUID.randomUUID()}.tmp")
        try {
            val req = Request.Builder().url(url).get().build()
            httpClient.newCall(req).execute().use { res ->
                if (!res.isSuccessful) {
                    val body = res.body?.string().orEmpty()
                    if (res.code == 401) onUnauthorized?.invoke()
                    throw ApiHttpException(res.code, parseApiError(res.code, body))
                }
                val body = res.body ?: throw IOException("Empty download body")
                tmp.outputStream().use { out -> body.byteStream().copyTo(out) }
            }
            if (!tmp.renameTo(destFile)) {
                tmp.copyTo(destFile, overwrite = true)
                tmp.delete()
            }
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
    }

    companion object {
        private const val NO_AUTH_HEADER = "X-Onritsu-No-Auth"

        private val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }

        fun parseApiError(code: Int, body: String): String {
            val parsed = runCatching {
                json.decodeFromString<ApiErrorBodyDto>(body).error?.trim()
            }.getOrNull()
            return if (!parsed.isNullOrBlank()) {
                parsed
            } else if (body.isNotBlank()) {
                "HTTP $code: ${body.trim().take(160)}"
            } else {
                "HTTP $code"
            }
        }
    }
}
