package com.music.bitchord.data

import android.content.Context
import androidx.startup.Initializer
import com.music.bitchord.data.settings.AppSettings
import com.music.bitchord.data.settings.TvSettings
import com.music.bitchord.playback.karaoke.RemoteKaraokeClient
import com.music.bitchord.ui.player.CanvasPlaybackLimits
import com.music.bitchord.ui.tv.DeviceType

/**
 * Runs once at process start, before any activity or the playback service, so
 * the TV-only hooks into the shared code are in place whichever of them gets
 * there first. Registered in the TV manifest.
 */
class TvStartup : Initializer<Unit> {
    override fun create(context: Context) {
        // On-device ML Karaoke is not feasible across TV hardware; enforce remote server only.
        RemoteKaraokeClient.remoteOnly = true
        TvSettings.init(context)
        com.music.bitchord.connect.LanConnect.init(context)
        if (TvSettings.karaokeServerUrl.value.isBlank()) {
            AppSettings.karaokeEnabled.value = false
        }
        TvUsbMusic.install()
        // Cap decorative looping canvas clips on TV so they do not compete with the compositor or lyrics.
        if (DeviceType.isTv(context)) {
            CanvasPlaybackLimits.maxFrameRate = 24
            CanvasPlaybackLimits.maxVideoWidth = 540
            CanvasPlaybackLimits.maxVideoHeight = 540
            CanvasPlaybackLimits.maxVideoBitrate = 2_500_000
            CanvasPlaybackLimits.useCompactBuffer = true
        }
        if (DeviceType.isLowRam(context)) {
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
}
