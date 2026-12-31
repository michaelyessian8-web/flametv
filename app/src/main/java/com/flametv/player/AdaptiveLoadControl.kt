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
 *   targetBufferSec = clamp(videoBitrate / networkBps * 30, 60, 120)
 *   targetBufferBytes = min(150 MB, videoBitrate * targetBufferSec / 8)
 *   baseMinMs = targetBufferSec * 1000
 *   baseMaxMs = min(120_000, targetBufferSec * 2000)
 *   maxBufferMs = min(baseMaxMs, duration or 120s)
 *   initialPlaybackThresholdMs = user's read-ahead target, capped to maxBufferMs
 *   minBufferMs = max(baseMinMs, initialPlaybackThresholdMs), capped to maxBufferMs
 *   bufferForPlaybackAfterRebufferMs = minBufferMs  (aggressive resume)
 *
 * The initial start threshold may exceed baseMinMs (aggressive start), in which
 * case minBufferMs is raised to match — Media3 requires
 * bufferForPlaybackMs <= minBufferMs <= maxBufferMs. The initial threshold is
 * owned by the ExoPlayerSession prebuffer gate (setInitialPlaybackThresholdMs)
 * and is capped to the file duration so small files start instead of stalling.
 */
class AdaptiveLoadControl(
    private val allocator: DefaultAllocator = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE)
) : LoadControl {

    /** Base min/max from the adaptive heuristic (before duration/initial clamps). */
    @Volatile
    private var baseMinMs: Int = 60_000
    @Volatile
    private var baseMaxMs: Int = 120_000
    /** Threshold before the very first playback starts. The prebuffer gate owns
     *  this (setInitialPlaybackThresholdMs). */
    @Volatile
    private var initialPlaybackThresholdMs: Int = 60_000
    @Volatile
    private var targetBufferBytes: Int = 150 * 1024 * 1024
    @Volatile
    private var durationMs: Long = C.TIME_UNSET

    @Volatile
    private var delegate: DefaultLoadControl = rebuild()

    /** Rebuild the delegate from current inputs, preserving Media3's invariants:
     *  1s <= bufferForPlaybackMs <= minBufferMs <= maxBufferMs and
     *  bufferForPlaybackAfterRebufferMs = minBufferMs (aggressive resume). */
    private fun rebuild(): DefaultLoadControl {
        val capMs = if (durationMs > 0 && durationMs != C.TIME_UNSET) durationMs else 120_000L
        val maxMs = baseMaxMs.toLong().coerceAtMost(capMs).toInt().coerceAtLeast(1_000)
        val threshold = initialPlaybackThresholdMs.coerceAtMost(maxMs).coerceAtLeast(1_000)
        val minMs = maxOf(baseMinMs, threshold).coerceAtMost(maxMs).coerceAtLeast(1_000)
        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(minMs, maxMs, threshold, minMs)
            .setTargetBufferBytes(targetBufferBytes)
            .setPrioritizeTimeOverSizeThresholds(false)
            .setBackBuffer(10_000, true)
            .build()
    }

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
        } else {
            60
        }

        baseMinMs = targetSec * 1000
        baseMaxMs = (targetSec * 2000).coerceAtMost(120_000)
        targetBufferBytes = if (vb > 0) {
            ((vb / 8) * targetSec).coerceAtMost(150 * 1024 * 1024L).toInt()
        } else {
            150 * 1024 * 1024
        }
        delegate = rebuild()
    }

    /** Set the file duration so buffer targets are capped to it (small files
     *  fully buffer instead of waiting for a 60s+ target that can never be met). */
    fun setDurationMs(ms: Long) {
        if (ms > 0 && ms != C.TIME_UNSET) {
            durationMs = ms
            delegate = rebuild()
        }
    }

    /** Set the one-time initial playback threshold (capped to the file duration
     *  and to maxBufferMs). Owned by the ExoPlayerSession prebuffer gate. */
    fun setInitialPlaybackThresholdMs(ms: Long) {
        initialPlaybackThresholdMs = ms.coerceIn(1_000L, 600_000L).toInt()
        delegate = rebuild()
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
