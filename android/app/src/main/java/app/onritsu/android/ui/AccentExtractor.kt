package app.onritsu.android.ui

import android.content.Context
import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object AccentExtractor {
    /** Null without a cover, or when it has no color to use. */
    suspend fun fromCover(context: Context, coverModel: Any?): Int? =
        loadSmallCover(context, coverModel ?: return null)?.let { fromSmallCover(it) }

    /** For a cover from [loadSmallCover]. */
    suspend fun fromSmallCover(cover: Bitmap): Int? = withContext(Dispatchers.Default) {
        val pixels = IntArray(cover.width * cover.height)
        cover.getPixels(pixels, 0, cover.width, 0, 0, cover.width, cover.height)
        AccentColor.strongest(AccentColor.shrink(pixels, cover.width, cover.height))
    }
}
