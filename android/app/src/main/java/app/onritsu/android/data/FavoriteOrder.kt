package app.onritsu.android.data

object FavoriteOrder {
    /**
     * Gives every server favorite a time that keeps the server's order (newest first). Times that
     * already fit stay as they are, so Favorites do not move around between two syncs. Favorites
     * the server gave no order for keep their known time.
     */
    fun assignTimes(
        serverOrder: List<String>,
        favorites: Collection<String>,
        known: Map<String, Long>,
        nowMs: Long,
    ): Map<String, Long> {
        val wanted = favorites.toHashSet()
        val result = LinkedHashMap<String, Long>(wanted.size)
        var limit = nowMs
        for (id in serverOrder) {
            if (!wanted.remove(id)) continue
            val time = known[id]?.takeIf { it in 1L..limit } ?: limit
            result[id] = time
            limit = time - 1L
        }
        for (id in favorites) {
            if (wanted.remove(id)) result[id] = known[id]?.takeIf { it > 0L } ?: nowMs
        }
        return result
    }
}
