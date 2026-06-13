package com.rafper.recorder.capture

import android.content.Context
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import com.rafper.recorder.encoder.SurfaceVideoEncoder
import com.rafper.recorder.muxer.FastMp4Muxer
import com.rafper.recorder.performance.PerformanceAutoTuner
import com.rafper.recorder.settings.RecorderSettings
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

class ScreenRecorderController(
    private val context: Context,
    private val mediaProjection: MediaProjection,
    initialSettings: RecorderSettings,
    private val callbacks: Callbacks
) {
    interface Callbacks {
        fun onRecordingStarted(file: File, settings: RecorderSettings)
        fun onSettingsDowngraded(settings: RecorderSettings, reason: String)
        fun onFatalError(error: Throwable)
        fun onRecordingStopped(file: File?)
    }

    private val controlThread = HandlerThread("rafper-recorder-control", Process.THREAD_PRIORITY_DISPLAY)
    private lateinit var control: Handler
    private val running = AtomicBoolean(false)
    private var settings = initialSettings
    private var outputFile: File? = null
    private var muxer: FastMp4Muxer? = null
    private var encoder: SurfaceVideoEncoder? = null
    private var virtualDisplay: VirtualDisplay? = null
    private lateinit var tuner: PerformanceAutoTuner

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            stop()
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        controlThread.start()
        control = Handler(controlThread.looper)
        tuner = PerformanceAutoTuner(settings) { next, reason ->
            control.post { downgradeInPlace(next, reason) }
        }
        mediaProjection.registerCallback(projectionCallback, control)
        control.post { startPipeline(settings) }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        if (::control.isInitialized) {
            control.post {
                stopPipeline()
                try {
                    mediaProjection.unregisterCallback(projectionCallback)
                } catch (_: RuntimeException) {
                }
                try {
                    mediaProjection.stop()
                } catch (_: RuntimeException) {
                }
                callbacks.onRecordingStopped(outputFile)
                controlThread.quitSafely()
            }
        }
    }

    fun notifyThermalWarning() {
        if (::tuner.isInitialized) tuner.onThermalWarning()
    }

    private fun startPipeline(newSettings: RecorderSettings) {
        try {
            settings = newSettings
            tuner.updateSettings(newSettings)
            val file = createOutputFile(context)
            outputFile = file
            val newMuxer = FastMp4Muxer(file.absolutePath) { tuner.onMuxerBackpressure() }
            val newEncoder = SurfaceVideoEncoder(newSettings, newMuxer, tuner) { error ->
                control.post { handleFatal(error) }
            }
            muxer = newMuxer
            encoder = newEncoder
            newEncoder.start()
            virtualDisplay = mediaProjection.createVirtualDisplay(
                "RafPerFastRecorder",
                newSettings.width,
                newSettings.height,
                newSettings.densityDpi,
                newSettings.virtualDisplayFlags,
                newEncoder.inputSurface,
                null,
                control
            )
            callbacks.onRecordingStarted(file, newSettings)
        } catch (t: Throwable) {
            handleFatal(t)
        }
    }

    private fun downgradeInPlace(next: RecorderSettings, reason: String) {
        if (!running.get()) return
        if (next == settings) return
        callbacks.onSettingsDowngraded(next, reason)
        stopPipeline()
        startPipeline(next)
    }

    private fun handleFatal(error: Throwable) {
        if (!running.get()) return
        callbacks.onFatalError(error)
        stop()
    }

    private fun stopPipeline() {
        try {
            virtualDisplay?.release()
        } catch (_: RuntimeException) {
        } finally {
            virtualDisplay = null
        }
        try {
            encoder?.requestStop()
        } finally {
            encoder = null
            muxer?.stopSafely()
            muxer = null
        }
    }

    companion object {
        fun optimizedSettingsForDisplay(context: Context): RecorderSettings {
            val metrics = context.resources.displayMetrics
            val sourceW = metrics.widthPixels.coerceAtLeast(1)
            val sourceH = metrics.heightPixels.coerceAtLeast(1)
            val longSideTarget = if (PerformanceAutoTuner.preferUltraLightForThisDevice()) 640 else 1280
            val scale = (longSideTarget.toFloat() / maxOf(sourceW, sourceH)).coerceAtMost(1f)
            var w = (sourceW * scale).roundToInt().align16().coerceAtLeast(320)
            var h = (sourceH * scale).roundToInt().align16().coerceAtLeast(240)
            if (w % 2 != 0) w++
            if (h % 2 != 0) h++
            val base = if (PerformanceAutoTuner.preferUltraLightForThisDevice()) {
                RecorderSettings.ultraLight(metrics.densityDpi)
            } else {
                RecorderSettings.performance(metrics.densityDpi)
            }
            return base.copy(width = w, height = h)
        }

        private fun Int.align16(): Int = ((this + 15) / 16) * 16

        private fun createOutputFile(context: Context): File {
            val dir = File(context.getExternalFilesDir(null), "recordings")
            if (!dir.exists()) dir.mkdirs()
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            return File(dir, "rafper_$stamp.mp4")
        }
    }
}
