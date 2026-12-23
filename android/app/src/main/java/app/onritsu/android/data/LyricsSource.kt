package app.onritsu.android.data

import android.content.Context
import android.net.Uri
import app.onritsu.android.BuildConfig
import app.onritsu.android.data.api.LyricsResponseDto
import app.onritsu.android.data.api.OnritsuApiClient
import app.onritsu.android.data.api.SyncedLineDto
import app.onritsu.android.data.api.executeCancellable
import app.onritsu.android.data.db.LyricsCacheEntity
import app.onritsu.android.data.db.OnritsuDao
import app.onritsu.android.data.db.TrackEntity
import app.onritsu.android.data.local.LocalScanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.text.Normalizer
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/** Looks for lyrics next to the file first, then on the server, then on LRCLIB if allowed. */
class LyricsSource(
    private val context: Context,
    private val dao: OnritsuDao,
    private val api: OnritsuApiClient,
    private val prefs: Prefs,
) {
    private val lrclib = LrclibClient(api.httpClient)

    suspend fun fetch(track: TrackEntity): LyricsResponseDto {
        readLyricsFile(track)?.let { return it }

        val remoteId = track.remoteId
        if (remoteId != null && api.isConfigured()) {
            val answer = resultOf { api.lyrics(remoteId, prefs.allowLrclib) }.getOrNull()
            if (answer != null) {
                if (answer.found) store(track.id, answer)
                return answer
            }
        }

        val cached = dao.getCachedLyrics(track.id)?.takeIf { it.source != LrclibClient.SOURCE || prefs.allowLrclib }
        // Other tags or another file can mean another song.
        val changedAt = dao.getTrackById(track.id)?.updatedAt ?: 0L
        if (cached != null && cached.fetchedAt >= changedAt && isFresh(cached, nowSec())) return cached.toResponse()
        if (!prefs.allowLrclib) return NONE

        // A failed request says nothing about the lyrics, so it is not stored.
        val fetched = resultOf { lrclib.find(track) }.getOrNull() ?: return NONE
        store(track.id, fetched)
        return fetched
    }

    private suspend fun readLyricsFile(track: TrackEntity): LyricsResponseDto? = withContext(Dispatchers.IO) {
        val sources = listOfNotNull(
            track.offlinePath?.takeIf { it.isNotBlank() }?.let { LocalScanner.lyricsNextTo(File(it)) },
            track.lyricsUri,
        ).distinct()
        sources.firstNotNullOfOrNull { address ->
            val bytes = runCatching {
                context.contentResolver.openInputStream(Uri.parse(address))?.use { readSmall(it) }
            }.getOrNull()
            bytes?.let { LyricsText.decode(it) }?.let { fromFile(it) }
        }
    }

    /** Null for files far too large to be lyrics. */
    private fun readSmall(input: InputStream): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return out.toByteArray()
            out.write(buffer, 0, count)
            if (out.size() > MAX_FILE_BYTES) return null
        }
    }

    private suspend fun store(trackId: String, lyrics: LyricsResponseDto) = dao.cacheLyrics(
        LyricsCacheEntity(
            trackId = trackId,
            source = lyrics.source,
            found = lyrics.found,
            instrumental = lyrics.instrumental,
            syncedJson = Json.encodeToString(lyrics.synced),
            plain = lyrics.plain,
            fetchedAt = nowSec(),
        ),
    )

    private fun LyricsCacheEntity.toResponse() = LyricsResponseDto(
        found = found,
        source = source,
        instrumental = instrumental,
        synced = syncedJson
            ?.let { runCatching { Json.decodeFromString<List<SyncedLineDto>>(it) }.getOrNull() }
            .orEmpty(),
        plain = plain,
    )

    private fun nowSec(): Long = System.currentTimeMillis() / 1000L

    companion object {
        private val NONE = LyricsResponseDto(found = false, source = "none")
        private const val RETRY_AFTER_SEC = 86_400L
        private const val MAX_FILE_BYTES = 1024 * 1024

        /** Songs without lyrics are asked for again after a day. */
        fun isFresh(entry: LyricsCacheEntity, nowSec: Long): Boolean =
            entry.found || nowSec - entry.fetchedAt < RETRY_AFTER_SEC

        fun fromFile(content: String): LyricsResponseDto? {
            if (content.isBlank()) return null
            val synced = LrcParser.parse(content)
            return LyricsResponseDto(
                found = true,
                source = if (synced.isEmpty()) "local_txt" else "local_lrc",
                instrumental = false,
                synced = synced,
                plain = if (synced.isEmpty()) content.trim() else synced.joinToString("\n") { it.text },
            )
        }
    }
}

/** Asks lrclib.net directly, for songs no server looks up. Same rules as the server. */
class LrclibClient(httpClient: OkHttpClient) {
    private val client = httpClient.newBuilder().callTimeout(8, TimeUnit.SECONDS).build()

    @Serializable
    data class Hit(
        val trackName: String? = null,
        val artistName: String? = null,
        val duration: Double? = null,
        val instrumental: Boolean = false,
        val syncedLyrics: String? = null,
        val plainLyrics: String? = null,
    )

    /** Throws when LRCLIB cannot be reached; `found = false` means it has nothing. */
    suspend fun find(track: TrackEntity): LyricsResponseDto {
        val title = nfc(track.title)
        val artist = nfc(track.artist)
        val exact = get("get") {
            addQueryParameter("track_name", title)
            addQueryParameter("artist_name", artist)
            addQueryParameter("duration", (track.durationMs / 1000L).coerceAtLeast(1L).toString())
            track.album?.let { addQueryParameter("album_name", nfc(it)) }
        }
        if (exact != null) {
            val lyrics = toResponse(json.decodeFromString<Hit>(exact))
            if (lyrics.found) return lyrics
        }
        val search = get("search") {
            addQueryParameter("track_name", title)
            addQueryParameter("artist_name", artist)
        }
        val best = search?.let { bestHit(json.decodeFromString<List<Hit>>(it), track) }
        return best?.let { toResponse(it) } ?: LyricsResponseDto(found = false, source = SOURCE)
    }

    private suspend fun get(path: String, query: HttpUrl.Builder.() -> Unit): String? {
        val request = Request.Builder()
            .url("https://lrclib.net/api/$path".toHttpUrl().newBuilder().apply(query).build())
            .header("User-Agent", "Onritsu/${BuildConfig.VERSION_NAME} (https://github.com/Ecologic3/onritsu)")
            .build()
        return client.executeCancellable(request) { res ->
            when {
                res.isSuccessful -> res.body?.string().orEmpty()
                res.code == 404 -> null
                else -> throw IOException("LRCLIB answered ${res.code}")
            }
        }
    }

    companion object {
        const val SOURCE = "lrclib"
        private const val MAX_DIFFERENCE_SEC = 3.0
        private val json = Json { ignoreUnknownKeys = true }

        private fun nfc(raw: String) = Normalizer.normalize(raw, Normalizer.Form.NFC)

        private val CREDITS = listOf("(feat", "[feat", " feat.", " feat ", "(ft", "[ft", " ft.", " ft ")
        private val ARTIST_SEPARATORS = charArrayOf(',', ';', '&', '/')

        /** Letters and digits of a name, without a guest credit at its end. */
        private fun nameKey(raw: String): String {
            val lower = Normalizer.normalize(raw, Normalizer.Form.NFKC).lowercase()
            val end = CREDITS.map { lower.indexOf(it) }.filter { it >= 0 }.minOrNull() ?: lower.length
            return M3u8Matcher.tagKey(lower.substring(0, end))
        }

        private fun sameArtist(a: String, b: String): Boolean {
            fun names(raw: String) = (listOf(raw) + raw.split(*ARTIST_SEPARATORS)).map { nameKey(it) }.filter { it.isNotEmpty() }
            return names(a).any { it in names(b) }
        }

        /** How far the length is off, or null when the hit is another song or another version of it. */
        private fun distanceSec(hit: Hit, track: TrackEntity): Double? {
            val title = nameKey(hit.trackName ?: return null)
            if (title.isEmpty() || title != nameKey(track.title)) return null
            if (!sameArtist(hit.artistName ?: return null, track.artist)) return null
            if (track.durationMs <= 0L) return null
            val distance = abs((hit.duration ?: return null) - track.durationMs / 1000.0)
            return distance.takeIf { it <= MAX_DIFFERENCE_SEC }
        }

        /** A search also returns covers, live and extended versions. Synced lyrics come first. */
        fun bestHit(hits: List<Hit>, track: TrackEntity): Hit? = hits
            .filter { toResponse(it).found }
            .mapNotNull { hit -> distanceSec(hit, track)?.let { hit to it } }
            .minWithOrNull(compareBy({ (hit, _) -> hit.syncedLyrics.isNullOrBlank() }, { (_, distance) -> distance }))
            ?.first

        fun toResponse(hit: Hit): LyricsResponseDto {
            val synced = hit.syncedLyrics?.let { LrcParser.parse(it) }.orEmpty()
            val plain = hit.plainLyrics?.takeIf { it.isNotBlank() }
            return LyricsResponseDto(
                found = hit.instrumental || synced.isNotEmpty() || plain != null,
                source = SOURCE,
                instrumental = hit.instrumental,
                synced = synced,
                plain = plain,
            )
        }
    }
}
