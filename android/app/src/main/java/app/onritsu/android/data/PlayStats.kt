package app.onritsu.android.data

import app.onritsu.android.data.api.StatsResponseDto
import app.onritsu.android.data.api.TopArtistStatDto
import app.onritsu.android.data.api.TopTrackStatDto
import app.onritsu.android.data.db.PlayEventEntity
import app.onritsu.android.data.db.TrackEntity

object PlayStats {
    private const val TOP = 15

    /** Skipped plays only show up in `skippedPlays`. Tracks whose file is missing are in no list. */
    fun compute(
        range: String,
        events: List<PlayEventEntity>,
        tracks: Map<String, TrackEntity>,
    ): StatsResponseDto {
        val (skipped, played) = events.partition { it.skipped }
        val byTrack = played.groupBy { it.trackId }
            .mapNotNull { (id, plays) -> tracks[id]?.takeIf { it.missingSince == null }?.let { it to plays } }
        return StatsResponseDto(
            range = range,
            totalPlays = played.size.toLong(),
            totalListenedMs = events.sumOf { it.listenedMs },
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
            topArtists = byTrack.groupBy { (track, _) -> track.artist }.map { (artist, entries) ->
                TopArtistStatDto(
                    artist = artist,
                    plays = entries.sumOf { (_, plays) -> plays.size.toLong() },
                    listenedMs = entries.sumOf { (_, plays) -> plays.sumOf { it.listenedMs } },
                )
            }.topArtists(),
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
        topArtists = (server.topArtists + device.topArtists).groupBy { it.artist }.map { (artist, parts) ->
            TopArtistStatDto(artist, parts.sumOf { it.plays }, parts.sumOf { it.listenedMs })
        }.topArtists(),
    )

    private fun List<TopTrackStatDto>.topTracks() =
        sortedWith(compareByDescending<TopTrackStatDto> { it.plays }.thenByDescending { it.listenedMs }).take(TOP)

    private fun List<TopArtistStatDto>.topArtists() = sortedByDescending { it.listenedMs }.take(TOP)
}
