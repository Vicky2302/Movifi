package com.movifi.core.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

/**
 * Media3 PCM [BaseAudioProcessor] inserting positive audio delay without modifying pitch
 * or speed. When [delayMs] is `<= 0` or stream format is non-PCM passthrough, processing
 * remains bypassed cleanly.
 */
@UnstableApi
class DelayAudioProcessor : BaseAudioProcessor() {

    private val delayMsAtomic = AtomicLong(0L)
    private var ringBuffer: ByteArray = ByteArray(0)
    private var readCursor: Int = 0
    private var writeCursor: Int = 0
    private var bufferedBytes: Int = 0
    private var silencePrefixRemainingBytes: Int = 0

    fun setDelayMs(delayMs: Long) {
        val clamped = delayMs.coerceIn(0L, MAX_POSITIVE_DELAY_MS)
        if (delayMsAtomic.getAndSet(clamped) != clamped) {
            recomputeDelayCapacity()
        }
    }

    fun getDelayMs(): Long = delayMsAtomic.get()

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
            inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
        ) {
            return AudioFormat.NOT_SET
        }
        return inputAudioFormat
    }

    override fun onFlush() {
        recomputeDelayCapacity()
    }

    override fun onReset() {
        ringBuffer = ByteArray(0)
        readCursor = 0
        writeCursor = 0
        bufferedBytes = 0
        silencePrefixRemainingBytes = 0
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining == 0) return

        val delayMs = delayMsAtomic.get()
        if (delayMs <= 0L || inputAudioFormat == AudioFormat.NOT_SET) {
            val out = replaceOutputBuffer(remaining)
            out.put(inputBuffer)
            out.flip()
            return
        }

        ensureRingCapacity(delayMs)
        val capacity = ringBuffer.size
        if (capacity <= 0) {
            val out = replaceOutputBuffer(remaining)
            out.put(inputBuffer)
            out.flip()
            return
        }

        // First emit silent frames up to target delay before draining delayed audio frames
        val totalOutputNeeded = remaining
        val out = replaceOutputBuffer(totalOutputNeeded)

        var inputLeft = remaining
        while (inputLeft > 0) {
            if (silencePrefixRemainingBytes > 0) {
                val silentChunk = min(inputLeft, silencePrefixRemainingBytes)
                for (i in 0 until silentChunk) {
                    out.put(0)
                }
                silencePrefixRemainingBytes -= silentChunk
                // Store arriving samples into ring buffer while emitting leading silence
                val copyBytes = ByteArray(silentChunk)
                inputBuffer.get(copyBytes)
                pushRing(copyBytes, silentChunk)
                inputLeft -= silentChunk
            } else if (bufferedBytes > 0) {
                val step = min(inputLeft, min(bufferedBytes, capacity - bufferedBytes + bufferedBytes))
                val popped = ByteArray(step)
                val poppedCount = popRing(popped, step)
                out.put(popped, 0, poppedCount)

                val pushArr = ByteArray(poppedCount)
                inputBuffer.get(pushArr)
                pushRing(pushArr, poppedCount)
                inputLeft -= poppedCount
            } else {
                val direct = ByteArray(inputLeft)
                inputBuffer.get(direct)
                out.put(direct)
                inputLeft = 0
            }
        }
        out.flip()
    }

    private fun recomputeDelayCapacity() {
        readCursor = 0
        writeCursor = 0
        bufferedBytes = 0
        val delayMs = delayMsAtomic.get()
        if (delayMs <= 0L || inputAudioFormat == AudioFormat.NOT_SET || inputAudioFormat.bytesPerFrame <= 0) {
            silencePrefixRemainingBytes = 0
            return
        }
        val bytes = targetDelayBytes(inputAudioFormat, delayMs)
        ringBuffer = ByteArray(bytes)
        silencePrefixRemainingBytes = bytes
    }

    private fun ensureRingCapacity(delayMs: Long) {
        val needed = targetDelayBytes(inputAudioFormat, delayMs)
        if (ringBuffer.size != needed && bufferedBytes == 0) {
            ringBuffer = ByteArray(needed)
            readCursor = 0
            writeCursor = 0
            silencePrefixRemainingBytes = needed
        }
    }

    private fun pushRing(data: ByteArray, length: Int) {
        val cap = ringBuffer.size
        if (cap == 0) return
        for (i in 0 until length) {
            if (bufferedBytes == cap) {
                readCursor = (readCursor + 1) % cap
                bufferedBytes--
            }
            ringBuffer[writeCursor] = data[i]
            writeCursor = (writeCursor + 1) % cap
            bufferedBytes++
        }
    }

    private fun popRing(dst: ByteArray, length: Int): Int {
        val cap = ringBuffer.size
        val actual = min(length, bufferedBytes)
        for (i in 0 until actual) {
            dst[i] = ringBuffer[readCursor]
            readCursor = (readCursor + 1) % cap
            bufferedBytes--
        }
        return actual
    }

    companion object {
        const val MAX_POSITIVE_DELAY_MS: Long = 2_000L

        internal fun targetDelayBytes(format: AudioFormat, delayMs: Long): Int {
            if (delayMs <= 0L || format == AudioFormat.NOT_SET) return 0
            val frames = (format.sampleRate.toLong() * delayMs) / 1_000L
            return (frames * format.bytesPerFrame.toLong()).toInt().coerceAtLeast(0)
        }
    }
}
