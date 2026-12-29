package com.flametv.player

import androidx.media3.common.C
import androidx.media3.common.audio.AudioFormat
import androidx.media3.common.audio.AudioProcessor
import java.nio.ByteBuffer

/**
 * Shifts decoded PCM audio by [offsetMs] to correct A/V desync estimated by
 * the host's AI + ffprobe. Positive [offsetMs] delays audio (prepend silence);
 * negative [offsetMs] advances audio (drop initial samples).
 *
 * Silence is all-zero bytes for every PCM encoding (16/24/32-bit and float),
 * so the same byte-level logic works with ExoPlayer's float output chain.
 */
class AvSyncAudioProcessor(private val offsetMs: Long) : AudioProcessor {
    @Volatile
    private var format = AudioFormat.AUDIO_FORMAT_DEFAULT
    private var pending = ByteArray(0)
    private var dropBytes = 0

    private fun bytesForOffset(): Int {
        val rate = format.sampleRateHz
        val frameSize = format.bytesPerFrame
        if (rate <= 0 || frameSize <= 0) return 0
        val frames = (kotlin.math.abs(offsetMs) * rate / 1000L)
            .coerceAtMost(5000L * rate / 1000L)
        return (frames * frameSize).toInt().coerceAtMost(MAX_PENDING_BYTES)
    }

    override fun configure(inputAudioFormat: AudioFormat): AudioFormat {
        format = inputAudioFormat
        val supported = when (inputAudioFormat.encoding) {
            C.ENCODING_PCM_16BIT, C.ENCODING_PCM_24BIT,
            C.ENCODING_PCM_32BIT, C.ENCODING_PCM_FLOAT -> true
            else -> false
        }
        if (!supported) throw UnhandledAudioFormatException(inputAudioFormat)
        reset()
        return inputAudioFormat
    }

    override fun isActive(): Boolean = offsetMs != 0L && format.bytesPerFrame > 0

    override fun queueInput(inputBuffer: ByteBuffer) {
        if (!isActive() || !inputBuffer.hasRemaining()) {
            inputBuffer.position(inputBuffer.limit())
            return
        }
        val incoming = ByteArray(inputBuffer.remaining())
        inputBuffer.get(incoming)
        if (offsetMs < 0L && dropBytes > 0) {
            val skip = minOf(dropBytes, incoming.size)
            dropBytes -= skip
            if (skip >= incoming.size) return
            pending += incoming.copyOfRange(skip, incoming.size)
        } else {
            pending += incoming
        }
        if (pending.size > MAX_PENDING_BYTES) {
            pending = pending.copyOfRange(pending.size - MAX_PENDING_BYTES, pending.size)
        }
    }

    override fun getOutput(outputBuffer: ByteBuffer) {
        if (!isActive() || pending.isEmpty() || !outputBuffer.hasRemaining()) return
        val count = minOf(outputBuffer.remaining(), pending.size)
        outputBuffer.put(pending, 0, count)
        pending = if (count >= pending.size) ByteArray(0)
        else pending.copyOfRange(count, pending.size)
    }

    override fun reset() {
        val bytes = bytesForOffset()
        pending = if (offsetMs > 0L && bytes > 0) ByteArray(bytes) else ByteArray(0)
        dropBytes = if (offsetMs < 0L) bytes else 0
    }

    companion object {
        private const val MAX_PENDING_BYTES = 12 * 1024 * 1024
    }
}
