package com.flametv.player

/** Pure state helpers for seeking, resume, retry debounce and fallback sets. */
object PlaybackStateUtils {

    /** Seek clamp that tolerates an unknown duration (0 before READY). */
    fun clampSeek(positionMs: Long, durationMs: Long): Long {
        val min = positionMs.coerceAtLeast(0L)
        return if (durationMs > 0L) min.coerceAtMost(durationMs) else min
    }

    fun clampResume(positionMs: Long, durationMs: Long, startFromBeginning: Boolean): Long =
        if (startFromBeginning) 0L else clampSeek(positionMs, durationMs)

    fun shouldDebounce(nowMs: Long, lastActionMs: Long, windowMs: Long = 600L): Boolean =
        lastActionMs > 0L && nowMs - lastActionMs < windowMs

    /** Index of the next candidate not in [tried], scanning forward then wrapping;
     *  -1 when every candidate has been tried or the list has <= 1 item. */
    fun <T> nextUntriedIndex(candidates: List<T>, currentIndex: Int, tried: Set<T>): Int {
        if (candidates.size <= 1) return -1
        val start = currentIndex.coerceIn(0, candidates.lastIndex)
        for (offset in 1..candidates.size) {
            val idx = (start + offset) % candidates.size
            if (candidates[idx] !in tried) return idx
        }
        return -1
    }
}
