package app.onritsu.android.data

import app.onritsu.android.data.api.DailyPlaysDto
import app.onritsu.android.data.api.StatsResponseDto
import app.onritsu.android.data.api.TopArtistStatDto
import app.onritsu.android.data.api.TopTrackStatDto
import app.onritsu.android.data.db.PlayEventEntity
import app.onritsu.android.data.db.TrackEntity
import java.time.Instant
import java.time.ZoneId

object PlayStats {
    private const val TOP_TRACKS = 15
    private const val TOP_ARTISTS = 12
    private const val DAYS = 60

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
        val byTrack = played.groupBy { it.trackId }.map { (id, plays) -> present.getValue(id) to plays }
        return StatsResponseDto(
            range = range,
            totalPlays = played.size.toLong(),
            totalListenedMs = known.sumOf { it.listenedMs },
            completedPlays = played.count { it.completed }.toLong(),
            skippedPlays = skipped.size.toLong(),
            topTracks = byTrack.map { (track, plays) ->
                TopTrackStatDto(
                    trackId = track.id,
                    title = track.title,
                    artist = track.artist,
                    plays = plays.size.toLong(),
                    listenedMs = plays.sumOf { it.listenedMs },
                )
            }.topTracks(),
            topArtists = byTrack.flatMap { (track, plays) -> artists.keysOf(track.artist).map { it to plays } }
                .groupBy({ it.first }, { it.second })
                .map { (key, entries) ->
                    TopArtistStatDto(
                        artist = artists.nameOf(key),
                        plays = entries.sumOf { it.size.toLong() },
                        listenedMs = entries.sumOf { plays -> plays.sumOf { it.listenedMs } },
                    )
                }.topArtists(),
            daily = byTrack.flatMap { (_, plays) -> plays }
                .groupBy { Instant.ofEpochSecond(it.startedAt).atZone(zone).toLocalDate().toString() }
                .map { (day, plays) -> DailyPlaysDto(day, plays.size.toLong()) }
                .lastDays(),
        )
    }

    /** Adds plays of on-device songs, which the server knows nothing about. */
    fun merge(server: StatsResponseDto, device: StatsResponseDto): StatsResponseDto = StatsResponseDto(
        range = server.range,
        totalPlays = server.totalPlays + device.totalPlays,
        totalListenedMs = server.totalListenedMs + device.totalListenedMs,
        completedPlays = server.completedPlays + device.completedPlays,
        skippedPlays = server.skippedPlays + device.skippedPlays,
        topTracks = (server.topTracks + device.topTracks).topTracks(),
        topArtists = (server.topArtists + device.topArtists).groupBy { Artists.keyOf(it.artist) }.map { (_, parts) ->
            TopArtistStatDto(parts.first().artist, parts.sumOf { it.plays }, parts.sumOf { it.listenedMs })
        }.topArtists(),
        daily = (server.daily + device.daily).groupBy { it.day }
            .map { (day, parts) -> DailyPlaysDto(day, parts.sumOf { it.plays }) }
            .lastDays(),
    )

    private fun List<DailyPlaysDto>.lastDays() = sortedBy { it.day }.takeLast(DAYS)

    private fun List<TopTrackStatDto>.topTracks() =
        sortedWith(compareByDescending<TopTrackStatDto> { it.plays }.thenByDescending { it.listenedMs }).take(TOP_TRACKS)

    private fun List<TopArtistStatDto>.topArtists() =
        sortedWith(compareByDescending<TopArtistStatDto> { it.listenedMs }.thenByDescending { it.plays }.thenBy { it.artist })
            .take(TOP_ARTISTS)
}
