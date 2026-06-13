package com.rafper.recorder.performance

import android.os.Build
import android.os.SystemClock
import com.rafper.recorder.settings.RecorderSettings
import kotlin.math.roundToInt

class PerformanceAutoTuner(
    initial: RecorderSettings,
    private val onDowngradeRequired: (RecorderSettings, String) -> Unit
) {
    private val frameTimesMs = LongArray(MAX_SAMPLES)
    private var writeIndex = 0
    private var sampleCount = 0
    private var current = initial
    private var lastDecisionMs = 0L
    private var lastBacklogSampleMs = 0L
    private var backlogStrikes = 0
    private var lowFpsStrikes = 0
    private var thermalStrikes = 0
    private var muxerStrikes = 0
    private var encodedFrames = 0

    fun updateSettings(settings: RecorderSettings) {
        current = settings
        writeIndex = 0
        sampleCount = 0
        encodedFrames = 0
        backlogStrikes = 0
        lowFpsStrikes = 0
        thermalStrikes = 0
        muxerStrikes = 0
        lastDecisionMs = SystemClock.elapsedRealtime()
    }

    fun onEncodedFrame() {
        encodedFrames++
        if ((encodedFrames and FRAME_SAMPLE_MASK) != 0) return
        val now = SystemClock.elapsedRealtime()
        frameTimesMs[writeIndex] = now
        writeIndex = (writeIndex + 1) % MAX_SAMPLES
        if (sampleCount < MAX_SAMPLES) sampleCount++
        evaluate(now)
    }

    fun onEncoderCallbackDelay(callbackGapMs: Long) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastBacklogSampleMs < BACKLOG_SAMPLE_INTERVAL_MS) return
        lastBacklogSampleMs = now
        if (callbackGapMs > current.maxEncoderCallbackGapMs) {
            backlogStrikes++
        } else if (backlogStrikes > 0) {
            backlogStrikes--
        }
        evaluate(now)
    }

    fun onMuxerBackpressure() {
        muxerStrikes += 2
        backlogStrikes++
        evaluate(SystemClock.elapsedRealtime())
    }

    fun onThermalWarning() {
        thermalStrikes += 2
        evaluate(SystemClock.elapsedRealtime())
    }

    private fun evaluate(nowMs: Long) {
        if (nowMs - lastDecisionMs < DECISION_INTERVAL_MS) return
        val fps = recentFps(nowMs)
        if (sampleCount >= MIN_SAMPLES_FOR_FPS && fps < current.targetFps * 0.90f) {
            lowFpsStrikes++
        } else {
            lowFpsStrikes = 0
        }

        val reason = when {
            thermalStrikes >= 2 -> "thermal pressure"
            muxerStrikes >= 2 -> "muxer/storage backlog"
            backlogStrikes >= 2 -> "encoder callback backlog"
            lowFpsStrikes >= 2 -> "fps ${fps.roundToInt()} below target ${current.targetFps}"
            else -> null
        } ?: return

        lastDecisionMs = nowMs
        backlogStrikes = 0
        lowFpsStrikes = 0
        thermalStrikes = 0
        muxerStrikes = 0
        val next = current.downgrade(reason)
        if (next != current) onDowngradeRequired(next, reason)
    }

    private fun recentFps(nowMs: Long): Float {
        if (sampleCount < 2) return current.targetFps.toFloat()
        var oldest = Long.MAX_VALUE
        var newest = Long.MIN_VALUE
        var valid = 0
        var i = 0
        while (i < sampleCount) {
            val t = frameTimesMs[i]
            if (nowMs - t <= FPS_WINDOW_MS) {
                if (t < oldest) oldest = t
                if (t > newest) newest = t
                valid++
            }
            i++
        }
        if (valid < 2) return current.targetFps.toFloat()
        val spanMs = (newest - oldest).coerceAtLeast(1L)
        return ((valid - 1) * FRAME_SAMPLE_STEP * 1000f) / spanMs
    }

    companion object {
        private const val MAX_SAMPLES = 64
        private const val FRAME_SAMPLE_STEP = 4
        private const val FRAME_SAMPLE_MASK = FRAME_SAMPLE_STEP - 1
        private const val MIN_SAMPLES_FOR_FPS = 8
        private const val FPS_WINDOW_MS = 1_800L
        private const val DECISION_INTERVAL_MS = 1_800L
        private const val BACKLOG_SAMPLE_INTERVAL_MS = 250L

        fun preferUltraLightForThisDevice(): Boolean {
            val model = (Build.MANUFACTURER + " " + Build.MODEL).lowercase()
            return model.contains("j7") || model.contains("note7") || Build.VERSION.SDK_INT <= 26
        }
    }
}
