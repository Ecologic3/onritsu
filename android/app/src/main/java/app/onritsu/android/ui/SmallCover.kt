package app.onritsu.android.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import coil.Coil
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.size.Precision
import coil.size.Scale

private const val SMALL_COVER = 128

/** The whole cover within 128x128, in memory the app can read. Null when there is none or it cannot be loaded. */
internal suspend fun loadSmallCover(context: Context, model: Any): Bitmap? {
    val request = ImageRequest.Builder(context)
        .data(model)
        .size(SMALL_COVER)
        .scale(Scale.FIT)
        .precision(Precision.EXACT)
        .allowHardware(false)
        // A cover this small must not take the place of the one the lists show.
        .memoryCachePolicy(CachePolicy.DISABLED)
        .build()
    return (Coil.imageLoader(context).execute(request).drawable as? BitmapDrawable)?.bitmap
}
