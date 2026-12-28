package com.music.bitchord.ui.tv

import android.content.Context
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import androidx.media3.common.MimeTypes

/** How much music-video picture this hardware can decode without falling behind. */
enum class TvVideoTier { LOW, MEDIUM, HIGH }

/**
 * The video caps for this TV, probed once at startup from its actual hardware
 * decoders. `ActivityManager.isLowRamDevice` alone misses the common TV case:
 * a box that reports enough RAM but has no 1080p hardware decoder (or only a
 * slow software one), which then decodes 1080p VP9 at a crawl. The tier is
 * chosen from what the decoders advertise, so a capable stick still gets
 * 1080p while a weak box opens at a height it can actually sustain.
 */
data class TvVideoProfile(
    val tier: TvVideoTier,
    val autoHeightCap: Int,
    val maxWidth: Int,
    val maxHeight: Int,
    val maxBitrate: Int,
    val maxFrameRate: Int,
    val targetBufferBytes: Int,
    val preferH264: Boolean = tier != TvVideoTier.HIGH,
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
                maxBitrate = 1_200_000,
                maxFrameRate = 30,
                targetBufferBytes = 4 * 1024 * 1024,
                preferH264 = true,
            )
            TvVideoTier.MEDIUM -> TvVideoProfile(
                tier = tier,
                autoHeightCap = 720,
                maxWidth = 1280,
                maxHeight = 720,
                maxBitrate = 2_500_000,
                maxFrameRate = 30,
                targetBufferBytes = 8 * 1024 * 1024,
                preferH264 = true,
            )
            TvVideoTier.HIGH -> TvVideoProfile(
                tier = tier,
                autoHeightCap = 1080,
                maxWidth = 1920,
                maxHeight = 1080,
                maxBitrate = 6_000_000,
                maxFrameRate = 60,
                targetBufferBytes = 16 * 1024 * 1024,
                preferH264 = false,
            )
        }

        /** Pure tier decision, separated from the probe for testing. */
        fun tierFor(isLowRam: Boolean, can720: Boolean, can1080: Boolean): TvVideoTier = when {
            isLowRam || !can720 -> TvVideoTier.LOW
            !can1080 -> TvVideoTier.MEDIUM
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

            val tier = tierFor(DeviceType.isLowRam(context), can720, can1080)
            // Prefer H.264 on LOW/MEDIUM tiers or whenever 1080p HW VP9 is absent while H.264 is present.
            val preferH264 = tier != TvVideoTier.HIGH || (!vp9_1080 && h264_1080)
            val profile = forTier(tier).copy(preferH264 = preferH264)
            cached = profile
            return profile
        }

        /**
         * Whether any hardware decoder on this device advertises [mime] at
         * this size. Software decoders are ignored on purpose: the tier is
         * about sustained hardware decode, and a software 1080p decoder is
         * exactly the slow path being avoided.
         */
        private fun decoderSupportsCodec(mime: String, width: Int, height: Int): Boolean {
            return try {
                val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
                val format = MediaFormat.createVideoFormat(mime, width, height)
                val decoder = list.findDecoderForFormat(format) ?: return false
                // Platform software decoders carry these names; they are
                // the slow path this tiering exists to avoid.
                if (decoder.startsWith("OMX.google") || decoder.startsWith("c2.android")) {
                    return false
                }
                val info = list.codecInfos.firstOrNull { it.name == decoder } ?: return false
                if (info.isEncoder) return false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !info.isHardwareAccelerated) {
                    return false
                }
                runCatching {
                    info.getCapabilitiesForType(mime).videoCapabilities?.isSizeSupported(width, height) == true
                }.getOrDefault(false)
            } catch (e: Exception) {
                false
            }
        }
    }
}
