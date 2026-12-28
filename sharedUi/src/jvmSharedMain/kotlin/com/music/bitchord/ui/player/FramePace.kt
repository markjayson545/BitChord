package com.music.bitchord.ui.player

/**
 * Shared vsync bucket anchor so independent throttled animations (e.g. moving
 * backdrop and lyric clock at 30 fps) land on the same even vsyncs instead of
 * drifting onto alternating frames and keeping a 60 Hz GPU pipeline saturated.
 */
internal object FramePaceAnchor {
    @Volatile
    private var anchorNanos: Long = Long.MIN_VALUE

    fun bucket(nowNanos: Long, periodNanos: Long): Long {
        if (periodNanos <= 0L) return 0L
        var anchor = anchorNanos
        if (anchor == Long.MIN_VALUE || nowNanos < anchor) {
            anchorNanos = nowNanos
            anchor = nowNanos
        }
        return ((nowNanos - anchor) + periodNanos / 4L) / periodNanos
    }

    /**
     * Returns the new bucket (`>= 0`) when the caller should advance on
     * [nowNanos], or `-1L` when it should wait for the next vsync.
     *
     * Pass `aligned = false` until the caller's first bucket transition so a
     * caller that started on an odd vsync snaps immediately onto the shared
     * anchor bucket; once aligned, [periodNanos] * 3/4 guards against jitter
     * double-ticks on both 60 Hz and 50 Hz displays.
     */
    fun shouldAdvance(
        nowNanos: Long,
        lastTickNanos: Long,
        lastBucket: Long,
        periodNanos: Long,
        aligned: Boolean = true,
    ): Long {
        if (periodNanos <= 0L) return 0L
        val currentBucket = bucket(nowNanos, periodNanos)
        if (lastBucket == Long.MIN_VALUE) return currentBucket
        val minDelta = if (aligned) (periodNanos * 3L) / 4L else 0L
        return if (currentBucket != lastBucket && (nowNanos - lastTickNanos) >= minDelta) {
            currentBucket
        } else {
            -1L
        }
    }

    internal fun resetForTest() {
        anchorNanos = Long.MIN_VALUE
    }
}
