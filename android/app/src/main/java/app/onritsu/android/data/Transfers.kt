package app.onritsu.android.data

/** Progress of a background download or upload batch. */
data class TransferState(
    val total: Int = 0,
    val done: Int = 0,
    val failed: Int = 0,
) {
    val isActive: Boolean
        get() = done + failed < total
}
