package app.onritsu.android.ui

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.onritsu.android.data.WantedSong
import app.onritsu.android.data.db.TrackEntity

private val COVER_SIZE = 42.dp

@Composable
internal fun SongRow(
    track: TrackEntity,
    cover: Any?,
    isCurrent: Boolean,
    /** Shows which songs play without the server. */
    markKept: Boolean,
    /** Null while nothing can be selected. */
    isSelected: Boolean?,
    onClick: () -> Unit,
    onMenu: (MenuAnchor) -> Unit,
    modifier: Modifier = Modifier,
    /** In place of the menu, while songs can be moved. Then a tap does nothing. */
    handle: @Composable (() -> Unit)? = null,
) {
    val colors = colors
    val anchor = remember { MenuAnchor() }
    ListRow(
        title = track.title,
        detail = if (track.album.isNullOrBlank()) track.artist else "${track.artist} - ${track.album}",
        value = formatMs(track.durationMs),
        isCurrent = isCurrent,
        isSelected = isSelected,
        modifier = modifier,
        onClick = onClick.takeIf { handle == null },
        onLongClick = if (isSelected == null) ({ onMenu(anchor) }) else null,
        leading = {
            if (isSelected != null) CheckBox(isSelected)
            Cover(cover, Modifier.size(COVER_SIZE))
        },
        marks = {
            if (markKept && track.isAvailableOffline) GlyphIcon(Glyph.PHONE, size = 13.dp, tint = colors.accent, label = "On this phone")
            if (track.isFavorite) GlyphIcon(Glyph.FAVORITE, size = 13.dp, tint = colors.heart, label = "Favorite")
        },
        trailing = handle ?: {
            IconAction(Glyph.MORE, "More", onClick = { onMenu(anchor) }, modifier = Modifier.menuAnchor(anchor))
        },
    )
}

/** A song that is not in the library yet. */
@Composable
internal fun FoundSongRow(
    title: String,
    detail: String?,
    cover: Any?,
    length: String,
    isCurrent: Boolean,
    isFailed: Boolean,
    onClick: () -> Unit,
    trailing: @Composable () -> Unit,
) {
    ListRow(
        title = title,
        detail = detail,
        detailColor = if (isFailed) colors.danger else colors.muted,
        value = length,
        isCurrent = isCurrent,
        onClick = onClick,
        leading = { Cover(cover, Modifier.size(COVER_SIZE)) },
        trailing = trailing,
    )
}

/** A song of an import that is not in the library yet. */
@Composable
internal fun MissingSongRow(song: WantedSong, anchor: MenuAnchor, onClick: () -> Unit, onMenu: () -> Unit) {
    ListRow(
        title = song.title,
        detail = if (song.album.isNullOrBlank()) song.artist else "${song.artist} - ${song.album}",
        value = if (song.plays > 0) countOf(song.plays, "play") else "",
        onClick = onClick,
        onLongClick = onMenu,
        leading = { Cover(null, Modifier.size(COVER_SIZE)) },
        marks = { if (song.isFavorite) GlyphIcon(Glyph.FAVORITE, size = 13.dp, tint = colors.heart, label = "Favorite") },
        trailing = { IconAction(Glyph.MORE, "More", onClick = onMenu, modifier = Modifier.menuAnchor(anchor)) },
    )
}

/** An artist, album or folder. */
@Composable
internal fun GroupRow(
    name: String,
    detail: String?,
    count: Int,
    cover: Any?,
    onClick: () -> Unit,
    glyph: Glyph = Glyph.ALL,
) {
    ListRow(
        title = name,
        detail = detail,
        value = "$count",
        onClick = onClick,
        leading = { Cover(cover, Modifier.size(COVER_SIZE), glyph = glyph) },
    )
}

@Composable
private fun ListRow(
    title: String,
    detail: String?,
    value: String,
    onClick: (() -> Unit)?,
    leading: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    detailColor: Color = colors.muted,
    isCurrent: Boolean = false,
    isSelected: Boolean? = null,
    onLongClick: (() -> Unit)? = null,
    marks: @Composable () -> Unit = {},
    trailing: @Composable (() -> Unit)? = null,
) {
    val colors = colors
    // A tap shows on the whole row, also behind the button at its end.
    val taps = remember { MutableInteractionSource() }
    Row(
        modifier.fillMaxWidth().rowMark(colors, isCurrent, isSelected == true).indication(taps, LocalIndication.current),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .weight(1f)
                .then(
                    if (onClick == null) {
                        Modifier.semantics(mergeDescendants = true) {}
                    } else {
                        Modifier.combinedClickable(
                            interactionSource = taps,
                            indication = null,
                            role = Role.Button,
                            onLongClickLabel = "More",
                            onLongClick = onLongClick,
                            onClick = onClick,
                        )
                    },
                )
                .semantics { if (isSelected != null) selected = isSelected }
                .padding(start = inset, end = if (trailing == null) inset else 0.dp)
                .padding(vertical = if (LocalWide.current) 7.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            leading()
            Column(Modifier.weight(1f)) {
                Line(
                    title,
                    color = if (isCurrent) colors.accent else colors.text,
                    weight = if (isCurrent) FontWeight.Bold else null,
                )
                if (detail != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                        marks()
                        Line(detail, size = 12.5.sp, color = detailColor)
                    }
                }
            }
            Line(value, size = 13.5.sp, color = if (isCurrent) colors.accent else colors.muted, digits = true)
        }
        trailing?.invoke()
    }
}

@Composable
private fun CheckBox(checked: Boolean) {
    val colors = colors
    Spacer(
        Modifier
            .size(18.dp)
            .drawBehind { if (checked) drawRect(colors.accent) }
            .border(2.dp, if (checked) colors.accent else colors.muted),
    )
}
