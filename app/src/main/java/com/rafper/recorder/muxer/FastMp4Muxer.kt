package com.rafper.recorder.muxer

import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Handler
import android.os.HandlerThread
import android.os.Message
import android.os.Process
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val NO_TRACK = -1
private const val MSG_DRAIN = 1
private const val MSG_STOP = 2
private const val QUEUE_CAPACITY = 8
private const val QUEUE_MASK = QUEUE_CAPACITY - 1
private const val INITIAL_SAMPLE_CAPACITY = 768 * 1024
private const val MAX_SAMPLE_CAPACITY = 3 * 1024 * 1024

class FastMp4Muxer(
    outputPath: String,
    private val onBackpressure: () -> Unit = {}
) : Handler.Callback {
    private val muxer = MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    private val muxerThread = HandlerThread("rafper-muxer", Process.THREAD_PRIORITY_DISPLAY + 1)
    private val queue = Array(QUEUE_CAPACITY) { EncodedSample(INITIAL_SAMPLE_CAPACITY) }
    private val stopped = AtomicBoolean(false)
    private val drainScheduled = AtomicBoolean(false)
    @Volatile private var started = false
    @Volatile private var videoTrackIndex = NO_TRACK
    @Volatile private var writeSeq = 0
    @Volatile private var readSeq = 0
    private var waitingForSyncFrame = false
    private lateinit var handler: Handler

    init {
        muxerThread.start()
        handler = Handler(muxerThread.looper, this)
    }

    fun addVideoTrack(format: MediaFormat) {
        if (started || stopped.get()) return
        synchronized(this) {
            if (started || stopped.get()) return
            videoTrackIndex = muxer.addTrack(format)
            muxer.start()
            started = true
        }
    }

    fun writeVideoSample(encodedData: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (!started || stopped.get() || info.size <= 0) return
        val isSync = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
        if (waitingForSyncFrame && !isSync) return
        val pending = writeSeq - readSeq
        if (pending >= QUEUE_CAPACITY) {
            waitingForSyncFrame = true
            onBackpressure()
            return
        }
        val sample = queue[writeSeq and QUEUE_MASK]
        if (sample.buffer.capacity() < info.size) {
            if (!sample.tryGrow(info.size.nextPowerOfTwo())) {
                waitingForSyncFrame = true
                onBackpressure()
                return
            }
        }
        encodedData.position(info.offset)
        encodedData.limit(info.offset + info.size)
        sample.buffer.clear()
        sample.buffer.put(encodedData)
        sample.buffer.flip()
        sample.info.set(0, info.size, info.presentationTimeUs, info.flags)
        writeSeq++
        waitingForSyncFrame = false
        scheduleDrain()
    }

    override fun handleMessage(msg: Message): Boolean {
        when (msg.what) {
            MSG_DRAIN -> drainOnMuxerThread()
            MSG_STOP -> stopOnMuxerThread(msg.obj as CountDownLatch)
        }
        return true
    }

    fun stopSafely(timeoutMs: Long = 1_500L) {
        if (!stopped.compareAndSet(false, true)) return
        val latch = CountDownLatch(1)
        Message.obtain(handler, MSG_STOP, latch).sendToTarget()
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            muxerThread.quitSafely()
        }
    }

    private fun scheduleDrain() {
        if (drainScheduled.compareAndSet(false, true)) {
            handler.sendEmptyMessage(MSG_DRAIN)
        }
    }

    private fun drainOnMuxerThread() {
        while (readSeq != writeSeq) {
            val sample = queue[readSeq and QUEUE_MASK]
            try {
                if (started && videoTrackIndex != NO_TRACK) {
                    muxer.writeSampleData(videoTrackIndex, sample.buffer, sample.info)
                }
            } catch (_: RuntimeException) {
                onBackpressure()
            }
            readSeq++
        }
        drainScheduled.set(false)
        if (readSeq != writeSeq) scheduleDrain()
    }

    private fun stopOnMuxerThread(latch: CountDownLatch) {
        drainOnMuxerThread()
        try {
            if (started) muxer.stop()
        } catch (_: RuntimeException) {
            // Some old encoders fail before the first sync frame; release still closes the file descriptor.
        } finally {
            try {
                muxer.release()
            } catch (_: RuntimeException) {
            }
            latch.countDown()
        }
    }

    private class EncodedSample(initialCapacity: Int) {
        var buffer: ByteBuffer = ByteBuffer.allocateDirect(initialCapacity)
            private set
        val info: MediaCodec.BufferInfo = MediaCodec.BufferInfo()

        fun tryGrow(newCapacity: Int): Boolean {
            if (newCapacity > MAX_SAMPLE_CAPACITY) return false
            buffer = ByteBuffer.allocateDirect(newCapacity)
            return true
        }
    }

    private fun Int.nextPowerOfTwo(): Int {
        var value = INITIAL_SAMPLE_CAPACITY
        while (value < this && value < MAX_SAMPLE_CAPACITY) value = value shl 1
        return value.coerceAtLeast(this)
    }

}
