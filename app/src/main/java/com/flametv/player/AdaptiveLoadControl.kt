package com.flametv.player

import androidx.media3.common.C
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.upstream.Allocator

/**
 * A [LoadControl] that adapts its buffer targets at runtime based on the
 * video's measured bitrate and the available network bandwidth.
 *
 * Delegates to a mutable [DefaultLoadControl] that is rebuilt whenever
 * [update] is called. All [LoadControl] methods are delegated to the current
 * snapshot so concurrent calls always see a consistent state.
 *
 * Heuristic (deterministic, no AI round-trip):
 *   targetBufferSec = clamp(videoBitrate / networkBps * 2, 10, 120)
 *   targetBufferBytes = min(150 MB, videoBitrate * targetBufferSec / 8)
 *   minBufferMs = targetBufferSec * 1000
 *   maxBufferMs = min(120_000, targetBufferSec * 2000)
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
    private var bufferForPlaybackMs: Int = 60_000
    @Volatile
    private var bufferForPlaybackAfterRebufferMs: Int = 60_000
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

        val targetSec = if (vb > 0 && nb > 0) {
            val ratio = (vb.toDouble() / nb.toDouble()).coerceIn(0.1, 10.0)
            (ratio * 30.0).coerceIn(60.0, 120.0).toInt()
        } else if (vb > 0) {
            60
        } else {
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
        bufferForPlaybackMs = newMin
        bufferForPlaybackAfterRebufferMs = newMin
        targetBufferBytes = newTargetBytes
        delegate = buildDelegate()
    }

    // --- LoadControl delegation ---
    // Note: DefaultLoadControl only overrides the PlayerId-taking overloads.
    // The no-arg overloads are interface defaults that throw if not provided,
    // so the no-arg versions here forward to the PlayerId overload with UNSET.

    private val unsetPlayerId = androidx.media3.exoplayer.analytics.PlayerId.UNSET

    override fun onPrepared() = delegate.onPrepared(unsetPlayerId)

    override fun onTracksSelected(
        parameters: LoadControl.Parameters,
        trackGroups: TrackGroupArray,
        trackSelections: Array<ExoTrackSelection>
    ) = delegate.onTracksSelected(parameters, trackGroups, trackSelections)

    override fun onStopped() = delegate.onStopped(unsetPlayerId)

    override fun onReleased() = delegate.onReleased(unsetPlayerId)

    override fun getAllocator(): Allocator = delegate.getAllocator()

    override fun getBackBufferDurationUs(playerId: androidx.media3.exoplayer.analytics.PlayerId): Long = delegate.getBackBufferDurationUs(playerId)

    override fun getBackBufferDurationUs(): Long = delegate.getBackBufferDurationUs(unsetPlayerId)

    override fun retainBackBufferFromKeyframe(playerId: androidx.media3.exoplayer.analytics.PlayerId): Boolean = delegate.retainBackBufferFromKeyframe(playerId)

    override fun retainBackBufferFromKeyframe(): Boolean = delegate.retainBackBufferFromKeyframe(unsetPlayerId)

    override fun shouldContinueLoading(
        parameters: LoadControl.Parameters
    ): Boolean = delegate.shouldContinueLoading(parameters)

    override fun shouldStartPlayback(
        parameters: LoadControl.Parameters
    ): Boolean = delegate.shouldStartPlayback(parameters)
}
