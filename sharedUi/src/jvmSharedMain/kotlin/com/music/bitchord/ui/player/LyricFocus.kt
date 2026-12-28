package com.music.bitchord.ui.player

import com.music.bitchord.data.lyrics.LyricLine

/** Keep every unfinished vocal visible, including overlaps spanning more than two rows. */
internal fun activeLyricRows(lines: List<LyricLine>, positionMs: Long): List<Int> {
    var latest = -1
    for (i in lines.lastIndex downTo 0) {
        if (lines[i].timeMs <= positionMs) {
            latest = i
            break
        }
    }
    if (latest < 0) return emptyList()
    var result: MutableList<Int>? = null
    for (index in 0 until latest) {
        val line = lines[index]
        if (!line.isGap &&
            (line.hasKnownEnd || line.background?.hasKnownEnd == true) &&
            line.timeMs <= positionMs && positionMs < line.endMs
        ) {
            val list = result ?: ArrayList<Int>(4).also { result = it }
            list.add(index)
        }
    }
    val list = result
    return if (list == null) {
        listOf(latest)
    } else {
        list.add(latest)
        list
    }
}

/** Allocation-free equivalent of `activeLyricRows(lines, positionMs).firstOrNull() ?: -1`. */
internal fun firstActiveLyricRow(lines: List<LyricLine>, positionMs: Long): Int {
    var latest = -1
    for (i in lines.lastIndex downTo 0) {
        if (lines[i].timeMs <= positionMs) {
            latest = i
            break
        }
    }
    if (latest < 0) return -1
    for (index in 0 until latest) {
        val line = lines[index]
        if (!line.isGap &&
            (line.hasKnownEnd || line.background?.hasKnownEnd == true) &&
            line.timeMs <= positionMs && positionMs < line.endMs
        ) {
            return index
        }
    }
    return latest
}
