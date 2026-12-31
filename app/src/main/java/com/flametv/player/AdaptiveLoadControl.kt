package com.flametv.player

import androidx.media3.common.C
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.common.MediaPeriodId
import androidx.media3.common.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.DefaultAllocator
import java.util.concurrent.atomic.AtomicReference

/**
 * A [LoadControl] that adapts its buffer targets at runtime based on the
 * video's measured bitrate and the available network bandwidth.
 *
 * Instead of a single fixed buffer (which either wastes memory on low-bitrate
 * streams or under-buffers high-bitrate ones), this control re-evaluates its
 * min/max buffer durations and target byte size whenever [update] is called.
 * The delegate [DefaultLoadControl] is rebuilt atomically so concurrent
 * [shouldContinueLoading] calls always see a consistent snapshot.
 *
 * Heuristic (no AI round-trip needed — deterministic and instant):
 *   targetBufferSec = clamp(videoBitrate / networkBps * 2, 10, 120)
 *   targetBufferBytes = min(150 MB, videoBitrate * targetBufferSec / 8)
 *   minBufferMs = targetBufferSec * 1000
 *   maxBufferMs = min(120_000, targetBufferSec * 1000 * 2)
 *   bufferForPlaybackMs = 2_000  (fast start)
 *   bufferForPlaybackAfterRebufferMs = 4_000 (fast resume)
 */
class AdaptiveLoadControl(
    private val allocator: DefaultAllocator = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE)
) : LoadControl {

    @Volatile
    private var minBufferMs: Int = 60_000
    @Volatile
    private var maxBufferMs: Int = 120_000
    @Volatile
    private var bufferForPlaybackMs: Int = 2_000
    @Volatile
    private var bufferForPlaybackAfterRebufferMs: Int = 4_000
    @Volatile
    private var targetBufferBytes: Int = 150 * 1024 * 1024

    @Volatile
    private var delegate: DefaultLoadControl = buildDelegate()

    private fun buildDelegate(): DefaultLoadControl =
        DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                minBufferMs,
                maxBufferMs,
                bufferForPlaybackMs,
                bufferForPlaybackAfterRebufferMs
            )
            .setTargetBufferBytes(targetBufferBytes)
            .setPrioritizeTimeOverSizeThresholds(false)
            .setBackBuffer(10_000, true)
            .build()

    /**
     * Update the adaptive buffer targets. Rebuilds the delegate atomically.
     * Safe to call from any thread.
     *
     * @param videoBitrateBps  measured video bitrate in bits/sec (0 = unknown)
     * @param networkBps       measured network throughput in bits/sec (0 = unknown)
     */
    fun update(videoBitrateBps: Long, networkBps: Long) {
        val vb = if (videoBitrateBps > 0) videoBitrateBps else 0L
        val nb = if (networkBps > 0) networkBps else 0L

        // Compute target buffer seconds based on bitrate/bandwidth ratio
        val targetSec = if (vb > 0 && nb > 0) {
            val ratio = (vb.toDouble() / nb.toDouble()).coerceIn(0.1, 10.0)
            (ratio * 30.0).coerceIn(10.0, 120.0).toInt()
        } else if (vb > 0) {
            // Known bitrate, unknown network: buffer 30s
            30
        } else {
            // Unknown everything: keep 60s default
            60
        }

        val newMin = targetSec * 1000
        val newMax = (targetSec * 2000).coerceAtMost(120_000)
        val newTargetBytes = if (vb > 0) {
            ((vb / 8) * targetSec).coerceAtMost(150 * 1024 * 1024L).toInt()
        } else {
            150 * 1024 * 1024
        }

        minBufferMs = newMin
        maxBufferMs = newMax
        bufferForPlaybackMs = 2_000
        bufferForPlaybackAfterRebufferMs = 4_000
        targetBufferBytes = newTargetBytes
        delegate = buildDelegate()
    }

    // --- LoadControl delegation ---

    override fun onPrepared() = delegate.onPrepared()

    override fun onTracksSelected(
        periodId: MediaPeriodId,
        trackGroups: androidx.media3.common.TrackGroupArray,
        trackSelections: Array<ExoTrackSelection>
    ) = delegate.onTracksSelected(periodId, trackGroups, trackSelections)

    override fun onStopped() = delegate.onStopped()

    override fun onReleased() = delegate.onReleased()

    override fun getAllocator() = delegate.getAllocator()

    override fun getBackBufferDurationUs(
        playbackSpeed: Float,
        rebuffering: Boolean
    ) = delegate.getBackBufferDurationUs(playbackSpeed, rebuffering)

    override fun shouldContinueLoading(
        playbackPositionUs: Long,
        bufferedDurationUs: Long,
        playbackSpeed: Float
    ) = delegate.shouldContinueLoading(playbackPositionUs, bufferedDurationUs, playbackSpeed)

    override fun shouldStartPlayback(
        bufferedDurationUs: Long,
        playbackSpeed: Float,
        rebuffering: Boolean
    ) = delegate.shouldStartPlayback(bufferedDurationUs, playbackSpeed, rebuffering)
}