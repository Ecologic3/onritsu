package app.onritsu.android.data.local

/**
 * JNI bridge to the Rust `onritsu-core` tag writer (`libonritsu_core_ffi.so`), built by
 * `scripts/build-android-ffi.sh`. A build without the library runs, but cannot edit on-device files.
 */
object CoreTagBridge {
    val isNativeLoaded: Boolean by lazy {
        try {
            System.loadLibrary("onritsu_core_ffi")
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    /**
     * Null and negative numbers leave a field unchanged, empty strings and 0 clear it.
     * Returns null on success and the error text otherwise.
     */
    @JvmStatic
    private external fun nativeWriteTags(
        path: String,
        title: String?,
        artist: String?,
        album: String?,
        albumArtist: String?,
        genre: String?,
        year: Int,
        trackNumber: Int,
        discNumber: Int,
        cover: String?,
    ): String?

    /**
     * Writes [edit] as the complete new state: fields that are null in it are cleared in the file.
     * Without a [cover], a JPEG or PNG, the one in the file stays.
     */
    fun writeTags(filePath: String, edit: LocalTagEdit, cover: String? = null) {
        check(isNativeLoaded) { "Tag editing is not available in this build" }
        val error = nativeWriteTags(
            path = filePath,
            title = edit.title,
            artist = edit.artist,
            album = edit.album.orEmpty(),
            albumArtist = edit.albumArtist.orEmpty(),
            genre = edit.genre.orEmpty(),
            year = edit.year ?: 0,
            trackNumber = edit.trackNumber ?: 0,
            discNumber = edit.discNumber ?: 0,
            cover = cover,
        )
        if (!error.isNullOrEmpty()) error(error)
    }
}
