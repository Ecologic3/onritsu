package app.onritsu.android.data

import app.onritsu.android.BuildConfig
import app.onritsu.android.data.api.executeCancellable
import app.onritsu.android.data.db.CoverCacheEntity
import app.onritsu.android.data.db.OnritsuDao
import app.onritsu.android.data.db.TrackEntity
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.text.Normalizer
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Finds a cover that services such as Discord can load: MusicBrainz names the release, the Cover
 * Art Archive has its front cover. The rules are the same as in `scripts/onritsu-presence.py`.
 */
class CoverSearch(
    httpClient: OkHttpClient,
    private val dao: OnritsuDao,
    /** Nobody is asked about songs that are only skipped through. */
    private val settleMs: Long = 2_000L,
    /** MusicBrainz allows one request a second. */
    private val pauseMs: Long = 1_100L,
    private val retryMs: List<Long> = listOf(2_000L, 5_000L),
) {
    @Serializable
    data class Alias(val name: String? = null)

    @Serializable
    data class Artist(
        val name: String? = null,
        @SerialName("sort-name") val sortName: String? = null,
        val aliases: List<Alias>? = null,
    )

    @Serializable
    data class Credit(val name: String? = null, val artist: Artist? = null)

    @Serializable
    data class Group(
        val id: String,
        val title: String? = null,
        @SerialName("secondary-types") val secondaryTypes: List<String>? = null,
        @SerialName("artist-credit") val credits: List<Credit>? = null,
    )

    @Serializable
    data class Release(
        val title: String? = null,
        val status: String? = null,
        val date: String? = null,
        @SerialName("release-group") val group: Group,
    )

    @Serializable
    data class Recording(
        val title: String? = null,
        val length: Long? = null,
        @SerialName("artist-credit") val credits: List<Credit>? = null,
        val releases: List<Release>? = null,
    )

    @Serializable
    private data class Groups(@SerialName("release-groups") val groups: List<Group> = emptyList())

    @Serializable
    private data class Recordings(val recordings: List<Recording> = emptyList())

    private val client = httpClient.newBuilder().callTimeout(10, TimeUnit.SECONDS).build()
    private val redirectClient = client.newBuilder().followRedirects(false).build()
    private val pace = Mutex()
    private var askedAtMs: Long? = null

    /** Null when there is no cover. Throws when that cannot be told right now. */
    suspend fun find(track: TrackEntity): String? {
        if (track.artist == "Unknown Artist") return null
        val album = track.album?.takeIf { it.isNotBlank() }
        if (album != null) {
            val cover = remembered("album\n${track.artist}\n$album") {
                firstCover(albumGroups(search("release-group", "releasegroup", album, track.artist, 10), album, track.artist))
            }
            if (cover != null) return cover
        }
        return remembered("song\n${track.artist}\n${track.title}\n${album.orEmpty()}") {
            firstCover(songGroups(search("recording", "recording", track.title, track.artist, 25), track))
        }
    }

    private suspend fun remembered(key: String, search: suspend () -> String?): String? {
        val known = dao.getCachedCover(key)
        if (known != null && (known.url != null || nowSec() - known.fetchedAt < RETRY_AFTER_SEC)) return known.url
        delay(settleMs)
        return search().also { dao.cacheCover(CoverCacheEntity(key, it, nowSec())) }
    }

    private suspend fun search(kind: String, field: String, name: String, artist: String, limit: Int): String {
        val artists = artistNames(artist).take(2).map { "artist:${quoted(it)}" }.distinct().joinToString(" OR ")
        val url = "https://musicbrainz.org/ws/2/$kind".toHttpUrl().newBuilder()
            .addQueryParameter("query", "$field:${quoted(name)} AND ($artists)")
            .addQueryParameter("fmt", "json")
            .addQueryParameter("limit", limit.toString())
            .build()
        return pace.withLock {
            askedAtMs?.let { delay(it + pauseMs - nowMs()) }
            try {
                send(client, Request.Builder().url(url)) { res ->
                    if (!res.isSuccessful) throw IOException("MusicBrainz answered ${res.code}")
                    res.body?.string().orEmpty()
                }
            } finally {
                askedAtMs = nowMs()
            }
        }
    }

    private suspend fun firstCover(groupIds: List<String>): String? {
        for (id in groupIds.take(MAX_COVERS)) {
            // The archive sends on to where it keeps the image. That address stays, unlike the one after it.
            val link = send(redirectClient, Request.Builder().url("https://coverartarchive.org/release-group/$id/front-500").head()) { res ->
                val target = res.header("Location")
                when {
                    target != null -> target.replaceFirst("http://", "https://")
                    res.isSuccessful -> res.request.url.toString()
                    res.code == 404 -> null
                    else -> throw IOException("Cover Art Archive answered ${res.code}")
                }
            } ?: continue
            val isImage = send(client, Request.Builder().url(link).head()) { res ->
                if (!res.isSuccessful && res.code != 404) throw IOException("Cover answered ${res.code}")
                res.isSuccessful && res.header("Content-Type").orEmpty().startsWith("image/")
            }
            if (isImage && link.length <= MAX_URL_LENGTH) return link
        }
        return null
    }

    /** Tries again when the other side is busy. */
    private suspend fun <T> send(client: OkHttpClient, builder: Request.Builder, read: (Response) -> T): T {
        val request = builder.header("User-Agent", "Onritsu/${BuildConfig.VERSION_NAME} (https://onritsu.app)").build()
        for (waitMs in retryMs) {
            try {
                return client.executeCancellable(request) { res ->
                    if (res.code == 429 || res.code >= 500) throw IOException("${request.url.host} answered ${res.code}")
                    read(res)
                }
            } catch (_: IOException) {
                delay(waitMs)
            }
        }
        return client.executeCancellable(request, read)
    }

    private fun nowMs() = System.nanoTime() / 1_000_000L

    private fun nowSec() = System.currentTimeMillis() / 1000L

    companion object {
        private const val RETRY_AFTER_SEC = 7 * 86_400L
        private const val MAX_COVERS = 3
        private const val MAX_LENGTH_DIFF_MS = 10_000L

        /** Discord takes no longer image links. */
        private const val MAX_URL_LENGTH = 256
        private const val CREDIT = """\s(?:feat|ft)\.?\s"""
        private val EXTRAS = Regex("""\s*[(\[]|$CREDIT|\s-\s(?:single|ep)$""", RegexOption.IGNORE_CASE)
        private val ARTIST_SEPARATORS = Regex("""[,;&/]|$CREDIT""", RegexOption.IGNORE_CASE)
        private val WORD_SEPARATORS = Regex("""[\s,]+""")
        private val json = Json { ignoreUnknownKeys = true }

        private fun nfkc(raw: String) = Normalizer.normalize(raw, Normalizer.Form.NFKC).trim()

        /** A name without what follows in brackets, guest credits and "- Single". */
        private fun mainPart(raw: String): String = nfkc(raw).let { name -> name.split(EXTRAS, 2)[0].ifEmpty { name } }

        fun nameKey(raw: String): String = mainPart(raw).let { name -> M3u8Matcher.tagKey(name).ifEmpty { name } }

        /** The order of the words does not count, because sort names are "Last, First". */
        fun artistKey(raw: String): String = mainPart(raw).let { name ->
            name.split(WORD_SEPARATORS).map { M3u8Matcher.tagKey(it) }.sorted().joinToString("").ifEmpty { name }
        }

        /** The whole credit and every artist in it. */
        private fun artistNames(credit: String): List<String> =
            listOf(nfkc(credit)) + nfkc(credit).split(ARTIST_SEPARATORS).map { it.trim() }.filter { it.isNotEmpty() }

        private fun quoted(name: String) = "\"${mainPart(name).replace("\\", "\\\\").replace("\"", "\\\"")}\""

        private fun isBy(credits: List<Credit>?, artist: String): Boolean {
            val names = credits.orEmpty().flatMap { credit ->
                listOf(credit.name, credit.artist?.name, credit.artist?.sortName) + credit.artist?.aliases.orEmpty().map { it.name }
            }
            val wanted = artistNames(artist).map { artistKey(it) }
            return names.any { name -> !name.isNullOrBlank() && artistKey(name) in wanted }
        }

        fun albumGroups(answer: String, album: String, artist: String): List<String> =
            json.decodeFromString<Groups>(answer).groups
                .filter { nameKey(it.title.orEmpty()) == nameKey(album) && isBy(it.credits, artist) }
                .map { it.id }

        /** The album of the song first, then the first official release that is not live or a compilation. */
        fun songGroups(answer: String, track: TrackEntity): List<String> =
            json.decodeFromString<Recordings>(answer).recordings
                .filter { song ->
                    val sameLength = song.length == null || track.durationMs <= 0L ||
                        abs(song.length - track.durationMs) <= MAX_LENGTH_DIFF_MS
                    sameLength && nameKey(song.title.orEmpty()) == nameKey(track.title) && isBy(song.credits, track.artist)
                }
                .flatMap { it.releases.orEmpty() }
                .sortedWith(
                    compareBy(
                        { track.album.isNullOrBlank() || nameKey(it.group.title ?: it.title.orEmpty()) != nameKey(track.album) },
                        { !it.group.secondaryTypes.isNullOrEmpty() },
                        { it.status != "Official" },
                        { it.date.orEmpty().ifEmpty { "9999" } },
                    ),
                )
                .map { it.group.id }
                .distinct()
    }
}
