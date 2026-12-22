package app.onritsu.android.data.local

/**
 * Bridge to the Rust `onritsu-core` UniFFI native library (`libonritsu_core_ffi.so`) for
 * writing embedded tags directly into local audio files on Android.
 *
 * When the optional native `.so` is packaged in `jniLibs/`, local tag writes execute via Rust `lofty`.
 * If absent (e.g. pure-JVM debug builds without NDK), returns a clean descriptive failure while
 * remote server tracks still edit tags directly via `PATCH /api/v1/tracks/{id}`.
 */
object CoreTagBridge {
    val isNativeLoaded: Boolean by lazy {
        runCatching {
            System.loadLibrary("onritsu_core_ffi")
            true
        }.getOrDefault(false)
    }

    external fun nativeWriteTags(
        path: String,
        title: String?,
        artist: String?,
        album: String?,
        year: Int,
        genre: String?,
    ): String?

    fun writeLocalTags(
        filePath: String,
        title: String?,
        artist: String?,
        album: String?,
        year: Int?,
        genre: String?,
    ): Result<Unit> {
        if (!isNativeLoaded) {
            return Result.failure(
                IllegalStateException(
                    "Native onritsu-core-ffi library not bundled in this build; run scripts/build-android-ffi.sh to enable local file tag writing.",
                ),
            )
        }
        val err = runCatching {
            nativeWriteTags(filePath, title, artist, album, year ?: -1, genre)
        }.getOrElse { return Result.failure(it) }

        return if (err.isNullOrEmpty()) Result.success(Unit) else Result.failure(IllegalStateException(err))
    }
}
