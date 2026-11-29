package tv.own.owntv.features.home

/**
 * The Trending pager under the hero buttons: ◀ ▶ on it go to the previous / next title. ▶ on the last
 * title wraps to the first, as the automatic advance does. ◀ on the first returns null: the key is not
 * the pager's, so focus moves left and the rail opens, as ◀ does from any left-most control.
 */
fun trendingPagerTarget(index: Int, count: Int, delta: Int): Int? = when {
    count < 2 -> null
    delta < 0 && index <= 0 -> null
    delta < 0 -> index - 1
    else -> (index + 1) % count
}

/**
 * Where the Trending pager sits after the list is rebuilt (a background refresh rewrites it). The title
 * on screen keeps its place even when the new list orders it differently; if it is gone, the old
 * position is kept, clamped into the new list, rather than jumping back to the first title.
 */
fun anchoredTrendingIndex(previousKey: String?, previousIndex: Int, newKeys: List<String>): Int {
    val moved = previousKey?.let { newKeys.indexOf(it) }?.takeIf { it >= 0 }
    return moved ?: previousIndex.coerceIn(0, (newKeys.size - 1).coerceAtLeast(0))
}
