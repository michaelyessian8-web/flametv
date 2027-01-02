package com.flametv.player

import androidx.media3.exoplayer.DefaultLoadControl

/**
 * Single-prebuffer, memory-safe [DefaultLoadControl] for the onn. 4K box
 * (2 GB RAM / 8 GB flash).
 *
 * Buffer once up front (4 s) to start playback quickly, then hold a 25–60 s
 * cushion (adaptive: up to the user's "Buffer ahead" choice, 15–120 s, hard
 * cap 180 s) to absorb transient network dips without pausing playback again.
 * The 48 MB byte cap (with prioritizeTimeOverSizeThresholds = false) keeps
 * high-bitrate 4K remuxes from exhausting the device's heap.
 *
 * A single immutable instance is created per ExoPlayer: Media3 1.11's
 * DefaultLoadControl keeps per-player state (loadingStates / allocator) that
 * must never be swapped mid-stream.
 */
object StreamLoadControl {
    const val MIN_BUFFER_MS = 25_000
    const val MAX_BUFFER_MS = 60_000
    const val BUFFER_FOR_PLAYBACK_MS = 4_000
    const val BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS = 15_000
    const val TARGET_BUFFER_BYTES = 48 * 1024 * 1024

    fun create(
        preBufferMs: Int = BUFFER_FOR_PLAYBACK_MS,
        rebufferMs: Int = BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
        /** Desired read-ahead cushion in ms; scales MIN/MAX buffer. */
        bufferAheadMs: Long = MAX_BUFFER_MS.toLong(),
        /** When true, keep almost nothing buffered: tiny in-memory gate, no
         *  read-ahead cushion and no pause-fill, so nothing is written to disk
         *  / precached beyond the active read window. */
        noBuffer: Boolean = false,
        /** No-rebuffer mode: fast start but a large ahead-cushion that keeps
         *  filling while playing (and on pause), so playback doesn't stall.
         *  Prefetch is bounded by device memory/bandwidth; if the source cannot
         *  sustain real-time the cushion is still as large as allowed. */
        noRebuffer: Boolean = false
    ): androidx.media3.exoplayer.LoadControl {
        val (minMs, maxMs, preMs, rebufMs, targetBytes, continueOnPause) = when {
            noBuffer -> {
                // Minimal in-memory gate only; no read-ahead cushion, no pause-fill.
                val tiny = 1_000
                TinyBuffers(tiny, tiny, 500, 1_000, 2 * 1024 * 1024, false)
            }
            noRebuffer -> {
                // Big cushion (up to 10 min), generous byte budget, continuous fill.
                TinyBuffers(30_000, 600_000, 5_000, 15_000, 256 * 1024 * 1024, true)
            }
            else -> {
                val mx = bufferAheadMs.coerceIn(MIN_BUFFER_MS.toLong(), 180_000L).toInt()
                val mn = minOf(MIN_BUFFER_MS, mx / 2)
                TinyBuffers(mn, mx, preBufferMs, rebufferMs, TARGET_BUFFER_BYTES, true)
            }
        }
        val base = DefaultLoadControl.Builder()
            .setBufferDurationsMs(minMs, maxMs, preMs, rebufMs)
            .setTargetBufferBytes(targetBytes)
            .setPrioritizeTimeOverSizeThresholds(false)
            .setBackBuffer(10_000, true)
            .build()
        return BufferingLoadControl(base, maxMs, targetBytes, continueOnPause)
    }
}

/** Small immutable bundle of load-control tuning knobs. */
private data class TinyBuffers(
    val minMs: Int,
    val maxMs: Int,
    val preMs: Int,
    val rebufMs: Int,
    val targetBytes: Int,
    val continueOnPause: Boolean
)

/** Wraps [DefaultLoadControl] so buffering continues on pause until the
 *  max buffer is reached (stale chunks evicted by the LRU cache evictor). */
class BufferingLoadControl(
    private val delegate: DefaultLoadControl,
    private val maxBufferMs: Int = StreamLoadControl.MAX_BUFFER_MS,
    private val maxBufferBytes: Int = StreamLoadControl.TARGET_BUFFER_BYTES,
    private val continueOnPause: Boolean = true
) : androidx.media3.exoplayer.LoadControl by delegate {
    // DefaultLoadControl in this Media3 version does not implement
    // getBackBufferDurationUs() (the interface default throws "not
    // implemented"), and ExoPlayer calls it while building. Return the back
    // buffer we configured (10 s) instead of crashing player creation.
    override fun getBackBufferDurationUs(): Long = 10_000_000L

    // DefaultLoadControl in this Media3 version doesn't implement this either;
    // ExoPlayer calls it while building and the interface default throws.
    override fun retainBackBufferFromKeyframe(): Boolean = true

    // Kotlin interface delegation does not forward Java default-method
    // overloads (the PlayerId variants), so ExoPlayer hits the LoadControl
    // interface defaults, which unconditionally throw. Forward every callback
    // ExoPlayer invokes to the real DefaultLoadControl explicitly.
    @Deprecated("Deprecated in Media3")
    override fun onPrepared() {
        // ExoPlayer uses the PlayerId overload; never call the throwing default.
    }

    override fun onPrepared(playerId: androidx.media3.exoplayer.analytics.PlayerId) {
        delegate.onPrepared(playerId)
    }

    override fun onTracksSelected(
        parameters: androidx.media3.exoplayer.LoadControl.Parameters,
        trackGroups: androidx.media3.exoplayer.source.TrackGroupArray,
        trackSelections: Array<androidx.media3.exoplayer.trackselection.ExoTrackSelection?>
    ) {
        delegate.onTracksSelected(parameters, trackGroups, trackSelections)
    }

    @Deprecated("Deprecated in Media3")
    override fun onStopped() {
        // ExoPlayer uses the PlayerId overload; never call the throwing default.
    }

    override fun onStopped(playerId: androidx.media3.exoplayer.analytics.PlayerId) {
        delegate.onStopped(playerId)
    }

    @Deprecated("Deprecated in Media3")
    override fun onReleased() {
        // ExoPlayer uses the PlayerId overload; never call the throwing default.
    }

    override fun onReleased(playerId: androidx.media3.exoplayer.analytics.PlayerId) {
        delegate.onReleased(playerId)
    }

    override fun getBackBufferDurationUs(playerId: androidx.media3.exoplayer.analytics.PlayerId): Long =
        delegate.getBackBufferDurationUs(playerId)

    override fun retainBackBufferFromKeyframe(playerId: androidx.media3.exoplayer.analytics.PlayerId): Boolean =
        delegate.retainBackBufferFromKeyframe(playerId)

    override fun shouldContinueLoading(parameters: androidx.media3.exoplayer.LoadControl.Parameters): Boolean {
        // Always let DefaultLoadControl drive normal playback. In minimal
        // (no-buffer) mode this is the only loading path and must never be
        // turned off wholesale.
        if (delegate.shouldContinueLoading(parameters)) return true
        if (!continueOnPause || parameters.playWhenReady) return false
        // User paused: keep filling the ahead cushion until either the time
        // target or the byte budget is reached. The byte cap is required on
        // 2 GB TV boxes; ignoring it can OOM on high-bitrate 4K streams.
        if (parameters.bufferedDurationUs >= maxBufferMs * 1000L) return false
        val allocator = delegate.allocator
        return maxBufferBytes <= 0 || allocator.totalBytesAllocated < maxBufferBytes
    }
}