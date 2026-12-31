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
 *   minBufferMs = targetBufferSec * 1000
 *   maxBufferMs = min(120_000, targetBufferSec * 2000)
 *   initialPlaybackThresholdMs = user's read-ahead target, capped to the file duration
 *   (start playback only after this much is buffered; aggressive cushion)
 *   bufferForPlaybackAfterRebufferMs = minBufferMs  (aggressive resume)
 *
 * The initial start threshold is NOT the ongoing min buffer: once playback has
 * started, rebuffers use the aggressive minBufferMs. The initial threshold is
 * owned by the ExoPlayerSession prebuffer gate (setInitialPlaybackThresholdMs)
 * and is capped to the file duration so small files start instead of stalling.
 */
class AdaptiveLoadControl(
    private val allocator: DefaultAllocator = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE)
) : LoadControl {

    @Volatile
    private var minBufferMs: Int = 60_000
    @Volatile
    private var maxBufferMs: Int = 120_000
    /** Threshold before the very first playback starts. The prebuffer gate owns
     *  this (setInitialPlaybackThresholdMs). Capped to maxBufferMs in buildDelegate. */
    @Volatile
    private var initialPlaybackThresholdMs: Int = 60_000
    @Volatile
    private var bufferForPlaybackAfterRebufferMs: Int = 60_000
    @Volatile
    private var targetBufferBytes: Int = 150 * 1024 * 1024
    @Volatile
    private var durationMs: Long = C.TIME_UNSET
    @Volatile
    private var lastVideoBitrateBps: Long = 0L
    @Volatile
    private var lastNetworkBps: Long = 0L

    @Volatile
    private var delegate: DefaultLoadControl = buildDelegate()

    private fun hardCapMs(): Long = if (durationMs > 0 && durationMs != C.TIME_UNSET && durationMs != C.TIME_END_OF_STREAM) durationMs else 120_000L

    private fun buildDelegate(): DefaultLoadControl {
        val playbackThreshold = initialPlaybackThresholdMs.coerceAtMost(maxBufferMs).coerceAtLeast(1_000)
        return DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                minBufferMs,
                maxBufferMs,
                playbackThreshold,
                bufferForPlaybackAfterRebufferMs
            )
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

        lastVideoBitrateBps = vb
        lastNetworkBps = nb

        val targetSec = if (vb > 0 && nb > 0) {
            val ratio = (vb.toDouble() / nb.toDouble()).coerceIn(0.1, 10.0)
            (ratio * 30.0).coerceIn(60.0, 120.0).toInt()
        } else if (vb > 0) {
            60
        } else {
            60
        }

        val cap = hardCapMs()
        val newMin = (targetSec * 1000L).coerceAtMost(cap).toInt().coerceAtLeast(1_000)
        val newMax = (targetSec * 2000L).coerceAtMost(120_000L).coerceAtMost(cap).toInt().coerceAtLeast(newMin)
        val newTargetBytes = if (vb > 0) {
            ((vb / 8) * targetSec).coerceAtMost(150 * 1024 * 1024L).toInt()
        } else {
            150 * 1024 * 1024
        }

        minBufferMs = newMin
        maxBufferMs = newMax
        // Keep the initial prebuffer threshold at least as low as the new max;
        // the gate owns its value, so never raise it here.
        if (initialPlaybackThresholdMs > newMax) initialPlaybackThresholdMs = newMax
        bufferForPlaybackAfterRebufferMs = newMin
        targetBufferBytes = newTargetBytes
        delegate = buildDelegate()
    }

    /** Set the file duration so buffer targets are capped to it (small files
     *  fully buffer instead of waiting for a 60s+ target that can never be met). */
    fun setDurationMs(ms: Long) {
        if (ms > 0 && ms != C.TIME_UNSET && ms != C.TIME_END_OF_STREAM) {
            durationMs = ms
            update(lastVideoBitrateBps, lastNetworkBps)
        }
    }

    /** Set the one-time initial playback threshold (capped to the file duration
     *  and to maxBufferMs). Owned by the ExoPlayerSession prebuffer gate. */
    fun setInitialPlaybackThresholdMs(ms: Long) {
        initialPlaybackThresholdMs = ms.coerceIn(1_000L, 600_000L).toInt()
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
