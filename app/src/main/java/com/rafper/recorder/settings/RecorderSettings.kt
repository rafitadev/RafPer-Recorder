package com.rafper.recorder.settings

import android.hardware.display.DisplayManager
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import kotlin.math.roundToInt

enum class RecorderPreset {
    PERFORMANCE_50FPS,
    BALANCED,
    ULTRA_LIGHT
}

enum class AudioMode {
    OFF,
    MIC_AUTO
}

data class RecorderSettings(
    val preset: RecorderPreset = RecorderPreset.PERFORMANCE_50FPS,
    val targetFps: Int = 50,
    val width: Int = 1280,
    val height: Int = 720,
    val densityDpi: Int,
    val bitRate: Int = 3_800_000,
    val iFrameIntervalSec: Int = 1,
    val audioMode: AudioMode = AudioMode.OFF,
    val virtualDisplayFlags: Int = DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
    val lowLatency: Boolean = true,
    val maxEncoderCallbackGapMs: Long = 80L
) {
    fun videoFormat(lowLatencyHints: Boolean = true): MediaFormat = baseVideoFormat().apply {
        setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        if (Build.VERSION.SDK_INT >= 23) {
            setInteger(MediaFormat.KEY_OPERATING_RATE, targetFps)
        }
        if (lowLatency && lowLatencyHints) {
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger("latency", 0)
            setInteger("vendor.qti-ext-enc-low-latency.enable", 1)
            setInteger("vendor.rtc-ext-enc-low-latency.enable", 1)
            setInteger("vendor.hisi-ext-low-latency-video-enable.value", 1)
        }
        setInteger("prepend-sps-pps-to-idr-frames", 1)
    }

    fun minimalVideoFormat(): MediaFormat = baseVideoFormat()

    private fun baseVideoFormat(): MediaFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
        setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameIntervalSec)
    }

    fun downgrade(reason: String): RecorderSettings {
        val thermal = reason.contains("thermal", true)
        val storage = reason.contains("muxer", true) || reason.contains("storage", true)
        val backlog = reason.contains("backlog", true) || storage
        val fpsDrop = reason.contains("fps", true)
        val nextSize = when {
            width > 960 -> 960 to 540
            width > 854 -> 854 to 480
            width > 640 -> 640 to 360
            width > 480 && (thermal || backlog || fpsDrop) -> 480 to 270
            else -> width to height
        }
        val sizeChanged = nextSize.first != width || nextSize.second != height
        val nextFps = when {
            sizeChanged -> targetFps
            targetFps > 45 && (thermal || backlog) -> 45
            targetFps > 40 -> 40
            targetFps > 30 -> 30
            else -> targetFps
        }
        val stressed = thermal || backlog || nextFps < targetFps
        val recommended = recommendedBitrate(nextSize.first, nextSize.second, nextFps, stressed)
        val nextBitrate = recommended
            .coerceAtMost((bitRate * if (storage) 0.68f else 0.80f).roundToInt())
            .coerceAtLeast(650_000)
        val nextPreset = when {
            nextSize.first <= 640 || nextFps <= 40 || thermal -> RecorderPreset.ULTRA_LIGHT
            nextSize.first <= 960 -> RecorderPreset.BALANCED
            else -> preset
        }
        return copy(
            preset = nextPreset,
            targetFps = nextFps,
            width = nextSize.first,
            height = nextSize.second,
            bitRate = nextBitrate,
            audioMode = AudioMode.OFF,
            maxEncoderCallbackGapMs = when {
                nextFps >= 50 -> 80L
                nextFps >= 45 -> 95L
                else -> 130L
            }
        )
    }

    companion object {
        fun performance(densityDpi: Int): RecorderSettings = RecorderSettings(
            preset = RecorderPreset.PERFORMANCE_50FPS,
            targetFps = 50,
            width = 1280,
            height = 720,
            densityDpi = densityDpi,
            bitRate = 3_800_000,
            iFrameIntervalSec = 1,
            audioMode = AudioMode.OFF,
            maxEncoderCallbackGapMs = 80L
        )

        fun balanced(densityDpi: Int): RecorderSettings = RecorderSettings(
            preset = RecorderPreset.BALANCED,
            targetFps = 45,
            width = 960,
            height = 540,
            densityDpi = densityDpi,
            bitRate = 2_400_000,
            iFrameIntervalSec = 1,
            audioMode = AudioMode.OFF,
            maxEncoderCallbackGapMs = 95L
        )

        fun ultraLight(densityDpi: Int): RecorderSettings = RecorderSettings(
            preset = RecorderPreset.ULTRA_LIGHT,
            targetFps = 40,
            width = 640,
            height = 360,
            densityDpi = densityDpi,
            bitRate = 1_100_000,
            iFrameIntervalSec = 1,
            audioMode = AudioMode.OFF,
            maxEncoderCallbackGapMs = 130L
        )

        fun recommendedBitrate(width: Int, height: Int, fps: Int, stressed: Boolean): Int {
            val pixels = width * height
            val bitsPerPixel = if (stressed) 0.045f else 0.060f
            return (pixels * fps * bitsPerPixel).roundToInt().coerceIn(650_000, 4_200_000)
        }
    }
}
