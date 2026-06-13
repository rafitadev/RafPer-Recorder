package com.rafper.recorder.encoder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.view.Surface
import com.rafper.recorder.muxer.FastMp4Muxer
import com.rafper.recorder.performance.PerformanceAutoTuner
import com.rafper.recorder.settings.RecorderSettings
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val CALLBACK_SAMPLE_MASK = 3

class SurfaceVideoEncoder(
    private val settings: RecorderSettings,
    private val muxer: FastMp4Muxer,
    private val tuner: PerformanceAutoTuner,
    private val onFatalError: (Throwable) -> Unit
) {
    private val stopped = AtomicBoolean(false)
    private val finished = CountDownLatch(1)
    private val callbackThread = HandlerThread("rafper-video-encoder", Process.THREAD_PRIORITY_DISPLAY)
    private lateinit var codec: MediaCodec
    lateinit var inputSurface: Surface
        private set

    fun start() {
        callbackThread.start()
        val handler = Handler(callbackThread.looper)
        var format = settings.videoFormat(lowLatencyHints = true)
        codec = createFastAvcEncoder()
        val callback = object : MediaCodec.Callback() {
            private var lastCallbackNs = System.nanoTime()
            private var outputCallbacks = 0

            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                val now = System.nanoTime()
                outputCallbacks++
                if ((outputCallbacks and CALLBACK_SAMPLE_MASK) == 0) {
                    tuner.onEncoderCallbackDelay((now - lastCallbackNs) / 1_000_000L)
                }
                lastCallbackNs = now
                try {
                    val encoded = codec.getOutputBuffer(index)
                    if (encoded != null && info.size > 0 && info.presentationTimeUs >= 0L) {
                        if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            muxer.writeVideoSample(encoded, info)
                            tuner.onEncodedFrame()
                        }
                    }
                } catch (t: Throwable) {
                    if (!stopped.get()) onFatalError(t)
                } finally {
                    try {
                        codec.releaseOutputBuffer(index, false)
                    } catch (_: RuntimeException) {
                    }
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) finished.countDown()
                }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                if (!stopped.get()) onFatalError(e)
                finished.countDown()
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                muxer.addVideoTrack(format)
            }
        }
        codec.setCallback(callback, handler)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        } catch (first: RuntimeException) {
            codec.release()
            format = settings.minimalVideoFormat()
            codec = createFastAvcEncoder()
            codec.setCallback(callback, handler)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        }
        inputSurface = codec.createInputSurface()
        codec.start()
    }

    fun requestStop(timeoutMs: Long = 1_200L) {
        if (!stopped.compareAndSet(false, true)) return
        try {
            codec.signalEndOfInputStream()
            finished.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
        }
        release()
    }

    fun release() {
        try {
            if (::inputSurface.isInitialized) inputSurface.release()
        } catch (_: RuntimeException) {
        }
        try {
            if (::codec.isInitialized) codec.stop()
        } catch (_: RuntimeException) {
        }
        try {
            if (::codec.isInitialized) codec.release()
        } catch (_: RuntimeException) {
        }
        callbackThread.quitSafely()
    }

    private fun createFastAvcEncoder(): MediaCodec {
        val codecName = selectHardwareAvcEncoder()
        return if (codecName != null) MediaCodec.createByCodecName(codecName) else MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    }

    private fun selectHardwareAvcEncoder(): String? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        val softwareHints = arrayOf("google", "sw", "c2.android", "omx.ffmpeg")
        for (info in list) {
            if (!info.isEncoder) continue
            if (!info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) }) continue
            val name = info.name.lowercase()
            if (softwareHints.any { name.contains(it) }) continue
            return info.name
        }
        return null
    }
}
