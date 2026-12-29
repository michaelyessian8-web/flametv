package com.flametv.player

/**
 * Placeholder reserved for an ExoPlayer A/V offset processor once a
 * Media3 version with per-backend audio processor chains is available.
 * ExoPlayer's audio delay is intentionally not applied here; the VLC
 * backend applies `audioDelayMs` via `--audio-desync`.
 */
object AvSyncAudioProcessor {
    const val UNSUPPORTED = "exo-delay-pending-media3-upgrade"
}
