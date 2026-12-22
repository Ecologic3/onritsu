package app.onritsu.android.ui

import android.content.Context
import android.graphics.drawable.BitmapDrawable
import androidx.compose.ui.graphics.Color
import androidx.palette.graphics.Palette
import coil.ImageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object AccentExtractor {
    suspend fun extractFromCover(
        context: Context,
        imageLoader: ImageLoader,
        coverModel: Any?,
    ): Color {
        if (coverModel == null) return OnritsuDefaultAccent
        return withContext(Dispatchers.IO) {
            runCatching {
                val req = ImageRequest.Builder(context)
                    .data(coverModel)
                    .size(128)
                    .allowHardware(false)
                    .build()
                val res = imageLoader.execute(req) as? SuccessResult ?: return@runCatching OnritsuDefaultAccent
                val bmp = (res.drawable as? BitmapDrawable)?.bitmap ?: return@runCatching OnritsuDefaultAccent
                val palette = Palette.from(bmp).generate()
                val rawInt = palette.getLightVibrantColor(
                    palette.getVibrantColor(
                        palette.getLightMutedColor(0xFF4CC9F0.toInt()),
                    ),
                )
                Color(rawInt)
            }.getOrDefault(OnritsuDefaultAccent)
        }
    }
}
