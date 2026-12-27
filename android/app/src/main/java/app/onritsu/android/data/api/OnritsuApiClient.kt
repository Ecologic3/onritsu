package app.onritsu.android.data.api

import app.onritsu.android.data.LibraryImport
import app.onritsu.android.data.serverErrorText
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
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
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.TimeUnit

class ApiHttpException(
    val statusCode: Int,
    message: String,
    val body: String = "",
) : IOException(message)

/** This app and the server are too far apart in age to work together. */
class IncompatibleServerException(message: String) : Exception(message)

/** Runs a blocking OkHttp call that is aborted when the calling coroutine is cancelled. */
internal suspend fun <T> OkHttpClient.executeCancellable(request: Request, block: (Response) -> T): T =
    withContext(Dispatchers.IO) {
        val call = newCall(request)
        coroutineScope {
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    call.cancel()
                }
            }
            try {
                call.execute().use(block)
            } finally {
                watcher.cancel()
            }
        }
    }

class OnritsuApiClient(
    private val serverUrlProvider: () -> String,
    private val tokenProvider: () -> String?,
    private val onUnauthorized: (() -> Unit)? = null,
    clientBuilder: OkHttpClient.Builder = OkHttpClient.Builder(),
) {
    val httpClient: OkHttpClient = clientBuilder
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .apply {
            // First in the chain, so it also covers streams and covers.
            interceptors().add(0) { chain ->
                val orig = chain.request()
                val noAuth = orig.header(NO_AUTH_HEADER) != null
                val builder = orig.newBuilder().removeHeader(NO_AUTH_HEADER)
                val configuredBase = baseUrl().toHttpUrlOrNull()
                val sameOrigin = configuredBase != null &&
                    orig.url.scheme == configuredBase.scheme &&
                    orig.url.host.equals(configuredBase.host, ignoreCase = true) &&
                    orig.url.port == configuredBase.port

                val token = tokenProvider()?.takeIf { it.isNotBlank() }
                val sentToken = token.takeIf { !noAuth && sameOrigin && orig.header("Authorization") == null }
                if (sentToken != null) builder.header("Authorization", "Bearer $sentToken")
                val res = chain.proceed(builder.build())
                // Only 401 ends a session, and only while the rejected token is still the current one.
                if (res.code == 401 && sentToken != null && sentToken == tokenProvider() &&
                    !orig.url.encodedPath.endsWith("/auth/logout")
                ) {
                    onUnauthorized?.invoke()
                }
                res
            }
        }
        .build()

    /** The server reads and checks each file before it answers. */
    private val uploadClient: OkHttpClient = httpClient.newBuilder()
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.MINUTES)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun baseUrl(): String = serverUrlProvider().trim().trimEnd('/')

    fun isConfigured(): Boolean = baseUrl().isNotBlank() && !tokenProvider().isNullOrBlank()

    fun streamUrl(remoteTrackId: String, quality: String = "original"): String {
        val base = "${baseUrl()}/api/v1/tracks/$remoteTrackId/stream"
        return if (quality == "original") base else "$base?quality=$quality"
    }

    fun fileUrl(remoteTrackId: String): String = "${baseUrl()}/api/v1/tracks/$remoteTrackId/file"

    fun coverUrl(remoteTrackId: String, size: Int = 512, coverHash: String? = null): String {
        val base = "${baseUrl()}/api/v1/tracks/$remoteTrackId/cover?size=$size"
        return if (coverHash.isNullOrBlank()) base else "$base&v=$coverHash"
    }

    private fun requireSuccess(res: Response) {
        if (res.isSuccessful) return
        val body = res.body?.string().orEmpty()
        throw ApiHttpException(res.code, parseApiError(res.code, body), body)
    }

    private suspend inline fun <reified T> executeJson(
        request: Request,
        client: OkHttpClient = httpClient,
    ): T = client.executeCancellable(request) { res ->
        requireSuccess(res)
        val body = res.body?.string().orEmpty()
        try {
            json.decodeFromString<T>(body)
        } catch (e: SerializationException) {
            throw ApiHttpException(res.code, "bad_response", body)
        }
    }

    private suspend fun executeUnit(request: Request) =
        httpClient.executeCancellable(request) { res -> requireSuccess(res) }

    suspend fun health(serverUrl: String): HealthDto {
        val clean = serverUrl.trim().trimEnd('/')
        val req = Request.Builder()
            .url("$clean/api/v1/health")
            .header(NO_AUTH_HEADER, "1")
            .get()
            .build()
        return executeJson(req)
    }

    /** Throws an [IncompatibleServerException] when either side has to be updated first. */
    suspend fun requireCompatible(serverUrl: String = baseUrl()): HealthDto {
        val server = health(serverUrl)
        if (server.apiVersion < MIN_SERVER_API_VERSION) throw serverTooOld()
        if (server.minAppApiVersion > API_VERSION) throw IncompatibleServerException("This app is too old for the server")
        return server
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
        return executeJson(req)
    }

    suspend fun logout() {
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/auth/logout")
            .post("".toRequestBody(null))
            .build()
        executeUnit(req)
    }

    suspend fun me(): MeResponseDto {
        val req = Request.Builder().url("${baseUrl()}/api/v1/auth/me").get().build()
        return executeJson(req)
    }

    suspend fun status(): ServerStatusDto {
        val req = Request.Builder().url("${baseUrl()}/api/v1/status").get().build()
        return executeJson(req)
    }

    /** Returns how many API keys were deleted with it. */
    suspend fun changePassword(currentPassword: String, newPassword: String): Int {
        val payload = buildJsonObject {
            put("current_password", currentPassword)
            put("new_password", newPassword)
            put("revoke_other_sessions", true)
        }.toString()
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/auth/change-password")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        return httpClient.executeCancellable(req) { res ->
            requireSuccess(res)
            // Older servers answer without a body.
            val body = res.body?.string().orEmpty().ifEmpty { "{}" }
            json.decodeFromString<PasswordChangeDto>(body).revokedApiKeys
        }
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

    suspend fun track(remoteTrackId: String): RemoteTrackDto {
        val req = Request.Builder().url("${baseUrl()}/api/v1/tracks/$remoteTrackId").get().build()
        return executeJson(req)
    }

    /** False only when the server answers that the track is gone, not when its file is missing for now. */
    suspend fun trackExists(remoteTrackId: String): Boolean {
        val req = Request.Builder().url("${baseUrl()}/api/v1/tracks/$remoteTrackId").get().build()
        return try {
            executeUnit(req)
            true
        } catch (e: ApiHttpException) {
            if (e.statusCode != 404) throw e
            e.message == "audio_file_missing"
        }
    }

    /** Favorite track ids, newest favorite first. */
    suspend fun favoriteTrackIds(): List<String> {
        val req = Request.Builder().url("${baseUrl()}/api/v1/smart-playlists/favorites").get().build()
        return executeJson<SmartPlaylistDto>(req).tracks.map { it.id }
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

    suspend fun importLibrary(data: LibraryImport): ImportReportDto {
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/import")
            .post(json.encodeToString(data).toRequestBody(jsonMedia))
            .build()
        return try {
            executeJson(req, uploadClient)
        } catch (e: ApiHttpException) {
            throw if (e.statusCode == 404) serverTooOld() else e
        }
    }

    /** Those of one playlist, or all of them. */
    suspend fun wantedSongs(playlistId: String?): List<WantedSongDto> {
        val query = playlistId?.let { "?playlist=$it" }.orEmpty()
        val req = Request.Builder().url("${baseUrl()}/api/v1/wanted-songs$query").get().build()
        return executeJson<WantedSongsResponseDto>(req).songs
    }

    suspend fun takeForWanted(wantedId: String, trackId: String) {
        val payload = buildJsonObject { put("track_id", trackId) }.toString()
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/wanted-songs/$wantedId/track")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        executeUnit(req)
    }

    suspend fun removeWanted(wantedId: String) {
        val req = Request.Builder().url("${baseUrl()}/api/v1/wanted-songs/$wantedId").delete().build()
        executeUnit(req)
    }

    private fun serverTooOld() = IncompatibleServerException("The server is too old for this app")

    suspend fun postNowPlaying(body: NowPlayingBodyDto) {
        val payload = json.encodeToString(body)
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/now-playing")
            .post(payload.toRequestBody(jsonMedia))
            .build()
        executeUnit(req)
    }

    suspend fun stats(range: String, tzOffsetMinutes: Int): StatsResponseDto {
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/stats?range=$range&tz_offset_minutes=$tzOffsetMinutes")
            .get()
            .build()
        return executeJson(req)
    }

    suspend fun importers(): ImportersResponseDto {
        val req = Request.Builder().url("${baseUrl()}/api/v1/importers").get().build()
        return executeJson(req)
    }

    suspend fun importerCapabilities(id: String): ImporterCapabilitiesDto =
        executeJson(Request.Builder().url("${baseUrl()}/api/v1/importers/$id/capabilities").get().build())

    /** Lets the importer read what its service gives its users, like [importLibrary]. */
    suspend fun importExport(importerId: String, export: RequestBody): ImportReportDto =
        executeJson(Request.Builder().url("${baseUrl()}/api/v1/importers/$importerId/library").post(export).build(), uploadClient)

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

    fun importerCoverUrl(importerId: String, itemId: String): String =
        "${baseUrl()}/api/v1/importers/$importerId/cover?id=${URLEncoder.encode(itemId, "UTF-8")}"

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

    /** Sends one file per request, so each one gets its own result and can be retried alone. */
    suspend fun uploadFile(
        libraryId: String,
        name: String,
        content: RequestBody,
        subfolder: String = "",
    ): UploadResponseDto {
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
        if (subfolder.isNotBlank()) {
            multipart.addFormDataPart("subfolder", subfolder.trim())
        }
        multipart.addFormDataPart("file", name, content)
        val req = Request.Builder()
            .url("${baseUrl()}/api/v1/libraries/$libraryId/upload")
            .post(multipart.build())
            .build()
        return executeJson(req, uploadClient)
    }

    /** Writes to a temporary file first. [checkSize] gets the length in bytes, or -1, and may refuse by throwing. */
    suspend fun downloadFile(url: String, destFile: File, checkSize: (Long) -> Unit = {}) {
        destFile.parentFile?.mkdirs()
        val tmp = File(destFile.parentFile, "${destFile.name}.${UUID.randomUUID()}$PARTIAL_SUFFIX")
        try {
            httpClient.executeCancellable(Request.Builder().url(url).get().build()) { res ->
                requireSuccess(res)
                val body = res.body ?: throw IOException("Empty download body")
                // The login page of a public Wi-Fi.
                if (body.contentType()?.type == "text") throw IOException(serverErrorText("bad_response"))
                checkSize(body.contentLength())
                tmp.outputStream().use { out -> body.byteStream().copyTo(out) }
            }
            withContext(Dispatchers.IO) {
                if (!tmp.renameTo(destFile)) {
                    tmp.copyTo(destFile, overwrite = true)
                    tmp.delete()
                }
            }
        } catch (e: Throwable) {
            tmp.delete()
            throw e
        }
    }

    companion object {
        private const val NO_AUTH_HEADER = "X-Onritsu-No-Auth"
        const val PARTIAL_SUFFIX = ".tmp"

        /** What this app was made for. Goes up together with API_VERSION of the server. */
        const val API_VERSION = 2

        /** The oldest server this app still works with. */
        const val MIN_SERVER_API_VERSION = 1

        val json = Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }

        /** The server also sends per-file reasons when it refuses a whole upload. */
        fun parseUploadError(body: String): UploadResponseDto? =
            runCatching { json.decodeFromString<UploadResponseDto>(body) }.getOrNull()
                ?.takeIf { it.failed.isNotEmpty() || it.failedDetails.isNotEmpty() }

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
