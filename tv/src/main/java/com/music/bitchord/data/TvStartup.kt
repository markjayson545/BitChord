package com.music.bitchord.data

import android.content.Context
import androidx.media3.common.MimeTypes
import androidx.startup.Initializer
import com.music.bitchord.data.innertube.InnerTubeXResolver
import com.music.bitchord.data.innertube.StreamResolver
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.TvSettings
import com.music.bitchord.playback.karaoke.RemoteKaraokeClient
import com.music.bitchord.playback.smart.TrackAnalyzer
import com.music.bitchord.ui.MainViewModel
import com.music.bitchord.ui.player.CanvasPlaybackLimits
import com.music.bitchord.ui.player.MusicVideoEngine
import com.music.bitchord.ui.player.MusicVideoLimits
import com.music.bitchord.ui.tv.DeviceType
import com.music.bitchord.ui.tv.TvVideoProfile
import com.music.bitchord.ui.tv.TvVideoTier

/**
 * Runs once at process start, before any activity or the playback service, so
 * the TV-only hooks into the shared code are in place whichever of them gets
 * there first. Registered in the TV manifest.
 */
class TvStartup : Initializer<Unit> {
    override fun create(context: Context) {
        // On-device ML Karaoke is not feasible across TV hardware; enforce remote server only.
        RemoteKaraokeClient.remoteOnly = true
        // TV does not display Top Picks; skip its cold-boot fan-out and stagger secondary feeds.
        MainViewModel.topPicksEnabled = false
        MainViewModel.staggerColdBootNetwork = true
        InnerTubeXResolver.warmDelayMs = 5_000L
        TvSettings.init(context)
        com.music.bitchord.connect.LanConnect.init(context)
        if (TvSettings.karaokeServerUrl.value.isBlank()) {
            AppSettings.karaokeEnabled.value = false
        }
        TvUsbMusic.install()
        val lowRam = DeviceType.isLowRam(context)
        // Cap decorative looping canvas clips on TV so they do not compete with the compositor or lyrics.
        if (DeviceType.isTv(context)) {
            CanvasPlaybackLimits.maxFrameRate = 24
            CanvasPlaybackLimits.maxVideoWidth = 540
            CanvasPlaybackLimits.maxVideoHeight = 540
            CanvasPlaybackLimits.maxVideoBitrate = 2_500_000
            CanvasPlaybackLimits.useCompactBuffer = true

            // Keep Automix background analysis from starving initial playback on 4-core TVs.
            TrackAnalyzer.forceLowPriority = true
            TrackAnalyzer.maxInferenceThreads = if (Runtime.getRuntime().availableProcessors() <= 4) 1 else 2
            TrackAnalyzer.trackStartGraceMs = 4_000L
            TrackAnalyzer.disableOnDeviceInference = lowRam

            // Music-video picture, tiered by this box's real hardware decoders:
            // loads saved quality prefs up front, enables 4K VP9/AV1 where HW decode exists,
            // primes high-latency TV OMX pipelines, and avoids eMMC write thrashing.
            MusicVideoEngine.init(context)
            val profile = TvVideoProfile.resolve(context)
            applyVideoProfile(profile, TvSettings.tvVideoAuto1080p.value, lowRam = lowRam)
        }
        if (lowRam) {
            val prefs = context.getSharedPreferences("bitchord_settings", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("tv_low_ram_defaults_applied", false)) {
                prefs.edit().apply {
                    if (!prefs.contains("reduce_animation")) putBoolean("reduce_animation", true)
                    if (!prefs.contains("reduce_dynamic_blur")) putBoolean("reduce_dynamic_blur", true)
                    if (!prefs.contains("animated_canvas")) putBoolean("animated_canvas", false)
                    putBoolean("tv_low_ram_defaults_applied", true)
                }.apply()
            }
        }
    }

    override fun dependencies(): List<Class<out Initializer<*>>> = emptyList()

    companion object {
        /** Pushes a resolved profile into the shared engine's limits. */
        fun applyVideoProfile(profile: TvVideoProfile, allowAuto1080p: Boolean, lowRam: Boolean = false) {
            MusicVideoLimits.autoHeightCap =
                if (allowAuto1080p) profile.autoHeightCap else minOf(profile.autoHeightCap, 720)
            MusicVideoLimits.maxVideoWidth = profile.maxWidth
            MusicVideoLimits.maxVideoHeight = profile.maxHeight
            MusicVideoLimits.maxVideoBitrate = profile.maxBitrate
            MusicVideoLimits.maxVideoFrameRate = profile.maxFrameRate
            MusicVideoLimits.targetBufferBytes = profile.targetBufferBytes
            MusicVideoLimits.hwAv1Supported = profile.hwAv1Supported
            StreamResolver.allowAv1Video = profile.hwAv1Supported
            MusicVideoLimits.useCompactBuffer = true
            MusicVideoLimits.preloadEnabled = true
            MusicVideoLimits.skipAlignmentMeasure = true
            // Give primary clients enough time before racing visionOS so 4K/2K isn't downgraded.
            MusicVideoLimits.visionOsDelayMs = 1_200L
            // Prime MediaTek/MStar ~650ms OMX hardware pipeline with enough cushion
            // for 4K VP9 without stalling on initial HTTP range reads.
            MusicVideoLimits.minBufferMs = 10_000
            MusicVideoLimits.maxBufferMs = if (profile.tier == TvVideoTier.UHD_4K) 25_000 else 18_000
            MusicVideoLimits.bufferForPlaybackMs = if (profile.tier == TvVideoTier.UHD_4K) 800 else 600
            MusicVideoLimits.bufferForPlaybackAfterRebufferMs = 1_500
            MusicVideoLimits.prefetchNextChunk = true
            MusicVideoLimits.readOnlyStreamDiskCache = true
            MusicVideoLimits.preferredVideoMimeTypes = when {
                profile.preferH264 -> listOf(
                    MimeTypes.VIDEO_H264,
                    MimeTypes.VIDEO_VP9,
                    MimeTypes.VIDEO_H265,
                    MimeTypes.VIDEO_AV1,
                )
                profile.hwAv1Supported -> listOf(
                    MimeTypes.VIDEO_VP9,
                    MimeTypes.VIDEO_AV1,
                    MimeTypes.VIDEO_H264,
                    MimeTypes.VIDEO_H265,
                )
                else -> listOf(
                    MimeTypes.VIDEO_VP9,
                    MimeTypes.VIDEO_H264,
                    MimeTypes.VIDEO_H265,
                    MimeTypes.VIDEO_AV1,
                )
            }
            MusicVideoLimits.diskCacheBytes = if (lowRam) 24L * 1024 * 1024 else 48L * 1024 * 1024
            MusicVideoLimits.initialChunkBytes = 256L * 1024
            MusicVideoLimits.streamChunkBytes = if (lowRam) 512L * 1024 else 1L * 1024 * 1024
            MusicVideoLimits.highResInitialChunkBytes = 512L * 1024
            MusicVideoLimits.highResChunkBytes = 2L * 1024 * 1024
        }
    }
}
