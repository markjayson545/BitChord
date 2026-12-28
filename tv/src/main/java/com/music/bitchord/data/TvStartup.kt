package com.music.bitchord.data

import android.content.Context
import androidx.media3.common.MimeTypes
import androidx.startup.Initializer
import com.music.bitchord.data.innertube.InnerTubeXResolver
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.TvSettings
import com.music.bitchord.playback.karaoke.RemoteKaraokeClient
import com.music.bitchord.ui.MainViewModel
import com.music.bitchord.ui.player.CanvasPlaybackLimits
import com.music.bitchord.ui.player.MusicVideoLimits
import com.music.bitchord.ui.tv.DeviceType
import com.music.bitchord.ui.tv.TvVideoProfile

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

            // Music-video picture, tiered by this box's real decoders: opening
            // height, decode caps, compact buffering, preload ahead of a
            // surface, and no alignment-measure wait on a version switch.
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
            MusicVideoLimits.useCompactBuffer = true
            MusicVideoLimits.preloadEnabled = true
            MusicVideoLimits.skipAlignmentMeasure = true
            MusicVideoLimits.visionOsDelayMs = 350L
            MusicVideoLimits.preferredVideoMimeTypes = if (profile.preferH264) {
                listOf(MimeTypes.VIDEO_H264, MimeTypes.VIDEO_VP9, MimeTypes.VIDEO_H265, MimeTypes.VIDEO_AV1)
            } else {
                listOf(MimeTypes.VIDEO_VP9, MimeTypes.VIDEO_H264, MimeTypes.VIDEO_H265, MimeTypes.VIDEO_AV1)
            }
            MusicVideoLimits.diskCacheBytes = if (lowRam) 24L * 1024 * 1024 else 48L * 1024 * 1024
            MusicVideoLimits.initialChunkBytes = 256L * 1024
            MusicVideoLimits.streamChunkBytes = if (lowRam) 512L * 1024 else 1L * 1024 * 1024
        }
    }
}
