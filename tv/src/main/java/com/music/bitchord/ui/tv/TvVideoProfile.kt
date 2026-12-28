package com.music.bitchord.ui.tv

import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodecList
import android.os.Build
import androidx.media3.common.MimeTypes

/** How much music-video picture this hardware can decode without falling behind. */
enum class TvVideoTier { LOW, MEDIUM, HIGH, UHD_4K }

/**
 * The video caps for this TV, probed once at startup from its actual hardware
 * decoders. `ActivityManager.isLowRamDevice` alone misses the common TV case:
 * a box with 1.75–3 GB RAM that carries full 4K60 VP9/AV1 hardware decoders
 * (or conversely a box with enough RAM but no 1080p hardware decoder). The tier
 * is chosen from what the hardware decoders advertise, so a 4K TV plays 4K
 * while a weak box stays at a height it can actually sustain.
 */
data class TvVideoProfile(
    val tier: TvVideoTier,
    val autoHeightCap: Int,
    val maxWidth: Int,
    val maxHeight: Int,
    val maxBitrate: Int?,
    val maxFrameRate: Int,
    val targetBufferBytes: Int,
    val preferH264: Boolean = tier == TvVideoTier.LOW || tier == TvVideoTier.MEDIUM,
    val hwVp9Supported: Boolean = false,
    val hwAv1Supported: Boolean = false,
) {
    companion object {
        @Volatile
        var cached: TvVideoProfile? = null

        fun forTier(tier: TvVideoTier): TvVideoProfile = when (tier) {
            TvVideoTier.LOW -> TvVideoProfile(
                tier = tier,
                autoHeightCap = 480,
                maxWidth = 854,
                maxHeight = 480,
                maxBitrate = 2_000_000,
                maxFrameRate = 30,
                targetBufferBytes = 4 * 1024 * 1024,
                preferH264 = true,
            )
            TvVideoTier.MEDIUM -> TvVideoProfile(
                tier = tier,
                autoHeightCap = 720,
                maxWidth = 1280,
                maxHeight = 720,
                maxBitrate = 5_000_000,
                maxFrameRate = 60,
                targetBufferBytes = 8 * 1024 * 1024,
                preferH264 = true,
            )
            TvVideoTier.HIGH -> TvVideoProfile(
                tier = tier,
                autoHeightCap = 1080,
                maxWidth = 1920,
                maxHeight = 1080,
                maxBitrate = 15_000_000,
                maxFrameRate = 60,
                targetBufferBytes = 16 * 1024 * 1024,
                preferH264 = false,
            )
            TvVideoTier.UHD_4K -> TvVideoProfile(
                tier = tier,
                autoHeightCap = 2160,
                maxWidth = 4096,
                maxHeight = 2160,
                maxBitrate = null,
                maxFrameRate = 60,
                targetBufferBytes = 24 * 1024 * 1024,
                preferH264 = false,
                hwVp9Supported = true,
            )
        }

        /**
         * Pure tier decision, separated from the probe for testing.
         * Decoupled from 2–3 GB TV RAM classification: true Android Go /
         * severe low-RAM only caps down when 1080p hardware decode is absent,
         * and 4K hardware VP9/AV1 decode unlocks [TvVideoTier.UHD_4K].
         */
        fun tierFor(
            isActivityLowRam: Boolean,
            can720: Boolean,
            can1080: Boolean,
            can2160: Boolean = false,
        ): TvVideoTier = when {
            isActivityLowRam && !can1080 -> TvVideoTier.LOW
            !can720 -> TvVideoTier.LOW
            !can1080 -> TvVideoTier.MEDIUM
            can2160 -> TvVideoTier.UHD_4K
            else -> TvVideoTier.HIGH
        }

        fun resolve(context: Context): TvVideoProfile {
            cached?.let { return it }
            val h264_720 = decoderSupportsCodec(MimeTypes.VIDEO_H264, 1280, 720)
            val h265_720 = decoderSupportsCodec(MimeTypes.VIDEO_H265, 1280, 720)
            val vp9_720 = decoderSupportsCodec(MimeTypes.VIDEO_VP9, 1280, 720)
            val av1_720 = decoderSupportsCodec(MimeTypes.VIDEO_AV1, 1280, 720)
            val can720 = h264_720 || h265_720 || vp9_720 || av1_720

            val h264_1080 = can720 && decoderSupportsCodec(MimeTypes.VIDEO_H264, 1920, 1080)
            val h265_1080 = can720 && decoderSupportsCodec(MimeTypes.VIDEO_H265, 1920, 1080)
            val vp9_1080 = can720 && decoderSupportsCodec(MimeTypes.VIDEO_VP9, 1920, 1080)
            val av1_1080 = can720 && decoderSupportsCodec(MimeTypes.VIDEO_AV1, 1920, 1080)
            val can1080 = h264_1080 || h265_1080 || vp9_1080 || av1_1080

            // YouTube serves 4K in VP9 and AV1 only (not H.264).
            val vp9_2160 = can1080 && decoderSupportsCodec(MimeTypes.VIDEO_VP9, 3840, 2160)
            val av1_2160 = can1080 && decoderSupportsCodec(MimeTypes.VIDEO_AV1, 3840, 2160)
            val can2160 = vp9_2160 || av1_2160

            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val memInfo = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(memInfo)
            val totalMb = if (am != null) memInfo.totalMem / (1024L * 1024L) else 4096L
            val isSevereLowRam = (am?.isLowRamDevice == true) || totalMb < 1400L

            val tier = tierFor(
                isActivityLowRam = isSevereLowRam,
                can720 = can720,
                can1080 = can1080,
                can2160 = can2160,
            )
            val hwVp9 = vp9_1080 || vp9_2160
            val hwAv1 = av1_1080 || av1_2160
            // Prefer H.264 on LOW/MEDIUM tiers or whenever 1080p+ HW VP9/AV1 is absent while H.264 is present.
            val preferH264 = (tier == TvVideoTier.LOW || tier == TvVideoTier.MEDIUM) ||
                (!hwVp9 && !hwAv1 && h264_1080)
            val lowRamUi = DeviceType.isLowRam(context)
            val base = forTier(tier)
            val bufferBytes = when {
                tier == TvVideoTier.UHD_4K && lowRamUi -> 20 * 1024 * 1024
                tier == TvVideoTier.UHD_4K -> 32 * 1024 * 1024
                else -> base.targetBufferBytes
            }
            val profile = base.copy(
                targetBufferBytes = bufferBytes,
                preferH264 = preferH264,
                hwVp9Supported = hwVp9,
                hwAv1Supported = hwAv1,
            )
            cached = profile
            return profile
        }

        /**
         * Whether any non-secure hardware decoder on this device advertises
         * [mime] at this size. Iterates all [MediaCodecList.codecInfos] so a
         * software decoder listed first never masks a capable hardware codec.
         */
        private fun decoderSupportsCodec(mime: String, width: Int, height: Int): Boolean {
            return try {
                val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                for (info in list.codecInfos) {
                    if (info.isEncoder) continue
                    val name = info.name
                    if (name.startsWith("OMX.google", ignoreCase = true) ||
                        name.startsWith("c2.android", ignoreCase = true)
                    ) continue
                    if (name.endsWith(".secure", ignoreCase = true)) continue
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !info.isHardwareAccelerated) {
                        continue
                    }
                    val supportsMime = info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
                    if (!supportsMime) continue
                    val supported = runCatching {
                        info.getCapabilitiesForType(mime).videoCapabilities?.isSizeSupported(width, height) == true
                    }.getOrDefault(false)
                    if (supported) return true
                }
                false
            } catch (_: Exception) {
                false
            }
        }
    }
}
