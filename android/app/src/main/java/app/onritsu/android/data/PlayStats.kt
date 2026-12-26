package app.onritsu.android.data

import app.onritsu.android.data.api.ArtistPlaysDto
import app.onritsu.android.data.api.DayPlaysDto
import app.onritsu.android.data.api.StatsResponseDto
import app.onritsu.android.data.api.TrackPlaysDto
import app.onritsu.android.data.db.PlayEventEntity
import app.onritsu.android.data.db.TrackEntity
import java.time.Instant
import java.time.ZoneId

/** Plays, and what to show as the cover of each of its tracks. */
class Stats(val plays: StatsResponseDto, val covers: List<Any?>)

object PlayStats {
    private const val TOP_ARTISTS = 12

    /** Skipped plays only show up in `skippedPlays`. Tracks that are gone count nowhere, like on the server. */
    fun compute(
        range: String,
        events: List<PlayEventEntity>,
        tracks: Map<String, TrackEntity>,
        artists: Artists = Artists.of(tracks.values),
        zone: ZoneId = ZoneId.systemDefault(),
    ): StatsResponseDto {
        val present = tracks.filterValues { it.missingSince == null }
        val known = events.filter { it.trackId in present }
        val (skipped, played) = known.partition { it.skipped }
        val songs = played.groupBy { it.trackId }.map { (id, plays) ->
            val track = present.getValue(id)
            TrackPlaysDto(id, track.title, track.artist, null, plays.size.toLong(), plays.sumOf { it.listenedMs })
        }.sortedWith(MOST_PLAYED)
        val places = songs.withIndex().associate { (place, song) -> song.trackId to place }
        return StatsResponseDto(
            range = range,
            totalPlays = played.size.toLong(),
            totalListenedMs = known.sumOf { it.listenedMs },
            completedPlays = played.count { it.completed }.toLong(),
            skippedPlays = skipped.size.toLong(),
            tracks = songs,
            artists = songs.withIndex().flatMap { song -> artists.keysOf(song.value.artist).map { it to song } }
                .groupBy({ it.first }, { it.second })
                .map { (key, own) ->
                    ArtistPlaysDto(artists.nameOf(key), own.sumOf { it.value.plays }, own.sumOf { it.value.listenedMs }, own.map { it.index })
                }.top(),
            days = played.groupBy { Instant.ofEpochSecond(it.startedAt).atZone(zone).toLocalDate().toString() }
                .toSortedMap()
                .map { (day, plays) ->
                    val own = plays.groupBy { places.getValue(it.trackId) }
                        .map { (place, times) -> SongPlays(place, times.size.toLong(), times.sumOf { it.listenedMs }) }
                    DayPlaysDto.of(day, own)
                },
        )
    }

    /** Adds plays of on-device songs, which the server knows nothing about. */
    fun merge(server: StatsResponseDto, device: StatsResponseDto): StatsResponseDto {
        if (device.totalPlays == 0L && device.skippedPlays == 0L) return server
        val all = server.tracks + device.tracks
        val order = all.indices.sortedWith { a, b -> MOST_PLAYED.compare(all[a], all[b]) }
        val places = IntArray(all.size).also { order.forEachIndexed { place, old -> it[old] = place } }
        fun moved(songs: List<SongPlays>, by: Int) = songs.map { it.copy(track = places[it.track + by]) }
        val shift = server.tracks.size
        return StatsResponseDto(
            range = server.range,
            totalPlays = server.totalPlays + device.totalPlays,
            totalListenedMs = server.totalListenedMs + device.totalListenedMs,
            completedPlays = server.completedPlays + device.completedPlays,
            skippedPlays = server.skippedPlays + device.skippedPlays,
            tracks = order.map { all[it] },
            artists = (server.artists.map { it to 0 } + device.artists.map { it to shift })
                .groupBy { (artist, _) -> Artists.keyOf(artist.artist) }
                .map { (_, parts) ->
                    ArtistPlaysDto(
                        artist = parts.first().first.artist,
                        plays = parts.sumOf { it.first.plays },
                        listenedMs = parts.sumOf { it.first.listenedMs },
                        tracks = parts.flatMap { (artist, by) -> artist.tracks.map { places[it + by] } }.sorted(),
                    )
                }.top(),
            days = (server.days.map { it.day to moved(it.songs, 0) } + device.days.map { it.day to moved(it.songs, shift) })
                .groupBy({ it.first }, { it.second })
                .toSortedMap()
                .map { (day, parts) -> DayPlaysDto.of(day, parts.flatten()) },
        )
    }

    private val MOST_PLAYED = compareByDescending<TrackPlaysDto> { it.plays }.thenByDescending { it.listenedMs }.thenBy { it.trackId }

    private fun List<ArtistPlaysDto>.top() =
        sortedWith(compareByDescending<ArtistPlaysDto> { it.plays }.thenByDescending { it.listenedMs }.thenBy { it.artist }).take(TOP_ARTISTS)
}
