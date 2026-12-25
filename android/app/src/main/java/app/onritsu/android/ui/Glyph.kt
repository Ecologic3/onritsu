package app.onritsu.android.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.unit.dp

private const val HEART_PATH = "M12 20S4 15 4 9.2A4.2 4.2 0 0 1 12 7a4.2 4.2 0 0 1 8 2.2C20 15 12 20 12 20z"

/** The icons of both apps. The same paths are in web/src/lib/icons.json, a test compares them. */
enum class Glyph(val stroke: String?, val fill: String? = null) {
    MENU("M4 7h16M4 12h16M4 17h16"),
    NOW("M3.5 12a8.5 8.5 0 1 0 17 0a8.5 8.5 0 1 0 -17 0zM9.8 12a2.2 2.2 0 1 0 4.4 0a2.2 2.2 0 1 0 -4.4 0z"),
    QUEUE("M4 6h16M4 11h16M4 16h8", "M15 14l6 3.5-6 3.5z"),
    ADD("M12 4v11M7 10.5l5 5 5-5M5 20h14"),
    STATS("M5 20v-7M12 20V5M19 20v-10"),
    LIST("M4 7h11M4 12h11M4 17h6M14.8 17a2.2 2.2 0 1 0 4.4 0a2.2 2.2 0 1 0 -4.4 0zM19.2 17V9"),
    ALL("M4.5 18a2.5 2.5 0 1 0 5 0a2.5 2.5 0 1 0 -5 0zM14.5 16a2.5 2.5 0 1 0 5 0a2.5 2.5 0 1 0 -5 0zM9.5 18V6l10-2v12"),
    HEART(HEART_PATH),
    FAVORITE(HEART_PATH, HEART_PATH),
    TOP("M4 17l5-6 4 3 7-8M15 6h5v5"),
    RECENT("M3.5 12a8.5 8.5 0 1 0 17 0a8.5 8.5 0 1 0 -17 0zM12 7v5l3.5 2"),
    NEVER("M3.5 12a8.5 8.5 0 1 0 17 0a8.5 8.5 0 1 0 -17 0zM6 18L18 6"),
    ARTIST("M8 8.5a4 4 0 1 0 8 0a4 4 0 1 0 -8 0zM4.5 20c1-4 4-5.5 7.5-5.5s6.5 1.5 7.5 5.5"),
    ALBUM("M4 4h16v16h-16zM8.5 12a3.5 3.5 0 1 0 7 0a3.5 3.5 0 1 0 -7 0z"),
    FOLDER("M3.5 19V5.5H10l2 2.5h8.5v11z"),
    GEAR("M4 7h9M17 7h3M4 17h3M11 17h9M13 7a2 2 0 1 0 4 0a2 2 0 1 0 -4 0zM7 17a2 2 0 1 0 4 0a2 2 0 1 0 -4 0z"),
    PLUS("M12 5v14M5 12h14"),
    FIND("M5 11a6 6 0 1 0 12 0a6 6 0 1 0 -12 0zM15.5 15.5L20 20"),
    SELECT("M4 6.5l1.5 1.5L8 5M4 16.5l1.5 1.5L8 15M12 7h8M12 17h8"),
    SORT("M7 5v14M4 16l3 3 3-3M17 19V5M14 8l3-3 3 3"),
    MORE(null, "M10.3 5.5a1.7 1.7 0 1 0 3.4 0a1.7 1.7 0 1 0 -3.4 0zM10.3 12a1.7 1.7 0 1 0 3.4 0a1.7 1.7 0 1 0 -3.4 0zM10.3 18.5a1.7 1.7 0 1 0 3.4 0a1.7 1.7 0 1 0 -3.4 0z"),
    PLAY(null, "M7 4.5v15l12.5-7.5z"),
    PAUSE(null, "M6.5 5h4v14h-4zM13.5 5h4v14h-4z"),
    PREV(null, "M19 5.5v13L9 12zM5.5 5.5h2.3v13H5.5z"),
    NEXT(null, "M5 5.5v13L15 12zM16.2 5.5h2.3v13h-2.3z"),
    SHUFFLE("M3.5 7h3.5l9 10h4.5M3.5 17h3.5l2.5-2.8M13 9.8L16 7h4.5M18 4.5L20.5 7 18 9.5M18 14.5l2.5 2.5-2.5 2.5"),
    REPEAT("M4.5 11V7.5h14M16 5l2.5 2.5L16 10M19.5 13v3.5h-14M8 19l-2.5-2.5L8 14"),
    ONE("M4.5 11V7.5h14M16 5l2.5 2.5L16 10M19.5 13v3.5h-14M8 19l-2.5-2.5L8 14M11 10.8l1.3-.8v4.5"),
    VOL("M4 9.5v5h3.5L12 18.5v-13L7.5 9.5zM15.5 9a4 4 0 0 1 0 6M18 6.5a8 8 0 0 1 0 11"),
    DOWN("M5 9l7 7 7-7"),
    BACK("M15 5l-7 7 7 7"),
    PHONE("M12 5v9M8.5 11l3.5 3.5 3.5-3.5M6 18.5h12"),
    EDIT("M5 19l1-4L16 5l3 3L9 18z"),
    CLOSE("M6 6l12 12M18 6L6 18"),
    SPEED("M4.5 17a8.5 8.5 0 1 1 15 0M12 13l4-4.5"),
    SLEEP("M19 14.5A8 8 0 0 1 9.5 5 8 8 0 1 0 19 14.5z"),
    LYRICS("M5 6h14M5 11h9M5 16h12"),
    EQ("M6 4v9M6 17v3M12 4v3M12 11v9M18 4v10M18 18v2M4 15h4M10 9h4M16 16h4"),
    REMOVE("M5 12h14"),
    NEXT1("M4 6h10M4 11h10M4 16h6M17 8v10M14 15l3 3 3-3"),
    LOGO("M4 10v4M8 7v10M12 4v16M16 8v8M20 10.5v3"),
    MUTE("M4 9.5v5h3.5L12 18.5v-13L7.5 9.5zM16 9.5l5 5M21 9.5l-5 5"),
    CHECK("M5 12.5l4.5 4.5L19 7.5"),
    DRAG("M5 9h14M5 15h14"),
    ;

    val vector: ImageVector by lazy(LazyThreadSafetyMode.NONE) {
        ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
            stroke?.let {
                addPath(
                    pathData = addPathNodes(it),
                    stroke = SolidColor(Color.Black),
                    strokeLineWidth = 1.8f,
                    strokeLineCap = StrokeCap.Round,
                    strokeLineJoin = StrokeJoin.Round,
                )
            }
            fill?.let { addPath(pathData = addPathNodes(it), fill = SolidColor(Color.Black)) }
        }.build()
    }
}
