package com.music.bitchord.playback.karaoke

import com.music.bitchord.playback.karaoke.StemSeparator.Companion.BINS
import com.music.bitchord.playback.karaoke.StemSeparator.Companion.CHANNELS
import com.music.bitchord.playback.smart.VocalTracker

/**
 * Vocals-only Karaoke's stems, from open-unmix's vocal mask ([VocalTracker.mask]): each
 * bin's voice share as the vocals, the rest of it as "other", and nothing for drums or
 * bass. The cut ([StemCut]) then works exactly as it does on the four stems; with drums
 * and bass empty their sliders change nothing, and "other" at 1 keeps all the backing.
 *
 * The two models share the frame grid (a 4096-point STFT every 1024 samples at 44.1 kHz,
 * frame `f` centred on sample `f * 1024`), so a mask frame lands on the stem frame it
 * stands for. Only the first [frames] are kept; a mask with fewer has the rest as backing.
 */
fun vocalStems(mask: VocalTracker.VocalMask, frames: Int): StemSeparator.Stems {
    require(mask.bins == BINS) { "vocal mask has ${mask.bins} bins, the stems $BINS" }
    val values = ByteArray(CHANNELS * BINS * frames)
    val shared = minOf(frames, mask.frames)
    for (channel in 0 until CHANNELS) {
        for (bin in 0 until BINS) {
            val from = (channel * BINS + bin) * mask.frames
            val to = (channel * BINS + bin) * frames
            mask.values.copyInto(values, destinationOffset = to, startIndex = from, endIndex = from + shared)
        }
    }
    return StemSeparator.Stems(values, frames, vocalsOnly = true)
}
