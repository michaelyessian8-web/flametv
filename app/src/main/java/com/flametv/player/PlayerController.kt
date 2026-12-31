package com.flametv.player

/** Phase of the one-time initial pre-buffer (ExoPlayer only; VLC returns IDLE). */
enum class PrebufferPhase { IDLE, WAITING, PLAYING, FAILED }

import android.graphics.Matrix
import android.view.TextureView

/** Capabilities shared by ExoPlayerSession and VlcPlaybackSession. */
interface PlayerController {
    fun play()
    fun pause()
    fun seekTo(positionMs: Long, whenReady: Boolean)
    fun getCurrentPosition(): Long
    fun getDuration(): Long
    fun isPlaying(): Boolean
    fun getCurrentAudioTrackIndex(): Int
    fun setAudioTrack(index: Int)
    fun getCurrentSubtitleTrackIndex(): Int
    fun setSubtitleTrack(index: Int)
    fun setPlaybackSpeed(speed: Float): Boolean
    /** Amplify quiet audio up to 200% when enabled. */
    fun setVolumeBoost(enabled: Boolean) {}
    fun release()

    val backendName: String
    /** Milliseconds buffered ahead of the playhead (for pre-buffer status). */
    val bufferedAheadMs: Long get() = 0L
    /** Initial pre-buffer phase (ExoPlayer only; VLC returns IDLE). */
    val prebufferPhase: PrebufferPhase get() = PrebufferPhase.IDLE
    /** Measured network throughput in bits/sec (0 = unknown/not measured). */
    val networkBps: Long get() = 0L
    val supportsSpeedControl: Boolean get() = true
    val supportsHardwareDecoderToggle: Boolean get() = false
}

/** True when an ExoPlayer/VLC track label denotes English audio or subtitles.
 *  Used to force English-only playback on multi-language videos. */
fun isEnglishTrack(name: String): Boolean {
    val n = name.lowercase()
    // Whole-word / ISO-code matches: en, eng, english, en-US, en_GB, etc.
    // Avoid substring hits like "Bengali" matching "eng".
    val tokens = Regex("[a-z]+").findAll(n).map { it.value }.toList()
    if (tokens.any { it == "english" || it == "eng" || it == "en" }) return true
    val raw = Regex("(?:^|[^a-z])(en|eng)[-_][a-z]{2}(?:[^a-z]|$)")
    return raw.containsMatchIn(n)
}

/** Centered video transform shared by both backends for aspect modes. */
object VideoTransform {
    fun apply(view: TextureView, videoWidth: Int, videoHeight: Int, pixelRatio: Float, mode: String) {
        val vw = view.width
        val vh = view.height
        if (videoWidth <= 0 || videoHeight <= 0 || vw <= 0 || vh <= 0) return
        val videoAspect = (videoWidth * pixelRatio) / videoHeight
        val viewAspect = vw.toFloat() / vh
        val sx: Float
        val sy: Float
        when (mode) {
            "Fill", "Zoom" -> {
                // Cover: scale so both dimensions fill, keeping center.
                if (videoAspect > viewAspect) {
                    sx = 1f; sy = videoAspect / viewAspect
                } else {
                    sx = viewAspect / videoAspect; sy = 1f
                }
            }
            "16:9", "4:3" -> {
                val target = if (mode == "16:9") 16f / 9f else 4f / 3f
                val boxScaleX: Float
                val boxScaleY: Float
                if (videoAspect > target) {
                    boxScaleX = 1f; boxScaleY = target / videoAspect
                } else {
                    boxScaleX = videoAspect / target; boxScaleY = 1f
                }
                val viewScaleX: Float
                val viewScaleY: Float
                if (target > viewAspect) {
                    viewScaleX = 1f; viewScaleY = viewAspect / target
                } else {
                    viewScaleX = target / viewAspect; viewScaleY = 1f
                }
                sx = boxScaleX * viewScaleX
                sy = boxScaleY * viewScaleY
            }
            else -> {
                // Fit: letterbox/pillarbox inside the view.
                if (videoAspect > viewAspect) {
                    sx = 1f; sy = viewAspect / videoAspect
                } else {
                    sx = videoAspect / viewAspect; sy = 1f
                }
            }
        }
        val matrix = Matrix()
        matrix.setScale(sx, sy, vw / 2f, vh / 2f)
        view.setTransform(matrix)
    }
}
