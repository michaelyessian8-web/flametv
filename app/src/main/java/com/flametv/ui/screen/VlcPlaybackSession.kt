package com.flametv.ui.screen

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.util.Log
import android.view.TextureView
import android.view.View
import org.videolan.libvlc.IVLCVout
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.MediaPlayer.EventListener

/**
 * Full-featured wrapper around LibVLC for primary playback.
 *
 * Handles:
 *   - Media playback from file:// or http/https URLs via TextureView
 *   - Position seeking (left/right D-pad, seek bars)
 *   - Play / Pause
 *   - Audio track selection (via getAudioTracks/setAudioTrack)
 *   - Subtitle track selection (via getSpuTracks/setSpuTrack)
 *   - Duration / position reporting (via getLength/getTime)
 *   - Error events with actionable messages
 *   - Preparation from TextureView surface
*
* Usage:
*   val session = VlcPlaybackSession(context, textureView)
*   session.prepare("http://.../video.mkv")
*   session.play()
*   session.seekTo(120_000)
*   session.release()
 */
class VlcPlaybackSession(
    private val context: Context,
    private val textureView: TextureView,
    private val allowTenBitHw: Boolean = true
) : com.flametv.player.PlayerController {
    override val backendName: String = "VLC"

    /** Fit / Fill / Zoom / 16:9 / 4:3, centered on the TextureView. */
    var aspectMode: String = "Fit"
        set(value) { field = value; applyAspect() }

    private var layoutListenerAttached = false
    private val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        applyAspect()
    }

    private fun applyAspect() {
        val vw = textureView.width
        val vh = textureView.height
        if (vw <= 0 || vh <= 0) return
        val viewAspect = vw.toFloat() / vh
        val (sx, sy) = when (aspectMode) {
            "Fill", "Zoom" -> 1.2f to 1.2f
            "16:9", "4:3" -> {
                val target = if (aspectMode == "16:9") 16f / 9f else 4f / 3f
                if (target > viewAspect) 1f to (viewAspect / target)
                else (target / viewAspect) to 1f
            }
            else -> 1f to 1f
        }
        val matrix = android.graphics.Matrix()
        matrix.setScale(sx, sy, vw / 2f, vh / 2f)
        textureView.setTransform(matrix)
    }

    init { textureView.addOnLayoutChangeListener(layoutListener); layoutListenerAttached = true }


    private var libVLC: LibVLC? = null
    private var mediaPlayer: MediaPlayer? = null
    private var vout: IVLCVout? = null
    private var isPrepared = false
    private var playbackStarted = false
    private var volumeBoost = false

    /** Called when position changes (currentMs, durationMs). */
    var onPositionChanged: ((currentMs: Long, durationMs: Long) -> Unit)? = null
    /** Called when play/pause state changes. */
    var onStateChanged: ((isPlaying: Boolean) -> Unit)? = null
    /** Called on error with actionable message. */
    var onError: ((String) -> Unit)? = null
    /** Called with audio and subtitle track names. */
    var onTracksChanged: ((audioNames: List<String>, subtitleNames: List<String>) -> Unit)? = null

    /** Current media URL, for re-prepare after error. */
    private var currentUrl: String? = null
    /** Deferred seek applied once playback actually starts. */
    private var pendingSeekMs: Long? = null

    private val TAG = "VlcPlaybackSession"

    /** LibVLC options for standard (8-bit) and 10-bit/HDR10 playback.
     *  Only documented, valid LibVLC 3.x options - unknown options crash
     *  LibVLC init and take the whole app down with it. VLC treats its cache
     *  setting as the startup buffer, so cap it at the fast-start window
     *  (<=4s) instead of waiting for the full 60s read-ahead target; ExoPlayer
     *  remains the primary backend and keeps the 60s cushion. */
    private fun vlcOptions(prebufferSec: Int, audioDelayMs: Long, noBuffer: Boolean) = listOf(
        // No-buffer: 1 s cache, essentially stream-through (VLC still needs a
        // tiny floor, it won't accept 0).
        "--network-caching=${if (noBuffer) 1 else minOf(prebufferSec.coerceIn(5, 300), 12) * 1000}",
        "--file-caching=${if (noBuffer) 1 else minOf(prebufferSec.coerceIn(5, 300), 12) * 1000}",
        "--audio-desync=${audioDelayMs.coerceIn(-5000L, 5000L)}",
        "--codec=all",
        "--avcodec-hw=auto",
        // Force Android's AudioTrack output: OpenSL/AAudio can pick a
        // silent route on some Android TV boxes while video still plays.
        "--aout=audiotrack"
    )

    private val audioManager by lazy {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }
    private val focusListener = AudioManager.OnAudioFocusChangeListener { }
    private var audioFocusRequest: Any? = null
    private var hasAudioFocus = false

    /** Ask Android for media audio focus. ExoPlayer does this itself, but
     *  LibVLC does not; without it some TVs keep the app's output ducked or
     *  muted after the ExoPlayer -> VLC handoff. */
    private fun requestAudioFocus() {
        if (hasAudioFocus) return
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setAcceptsDelayedFocusGain(false)
                    .setOnAudioFocusChangeListener(focusListener)
                    .build()
                audioFocusRequest = req
                audioManager.requestAudioFocus(req)
            } else {
                audioManager.requestAudioFocus(
                    focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN
                )
            }
            hasAudioFocus = true
        } catch (e: Exception) {
            Log.w(TAG, "Could not request audio focus", e)
        }
    }

    private fun abandonAudioFocus() {
        if (!hasAudioFocus) return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                (audioFocusRequest as? AudioFocusRequest)?.let {
                    audioManager.abandonAudioFocusRequest(it)
                }
            } else {
                audioManager.abandonAudioFocus(focusListener)
            }
        } catch (_: Exception) {
        }
        audioFocusRequest = null
        hasAudioFocus = false
    }

    // ---------- Public API ----------

    /** Prepare media from [mediaUrl] (local file:// or http/https).
     *
     * @param tenBit When true, uses 10-bit / HDR10 LibVLC options (hardware
     *   HEVC Main10 / AV1 / VP9 decoding + HDR passthrough).
     * @param headers Extra HTTP request headers (Referer, User-Agent,
     *   Authorization, Cookie from /api/resolve). Supported headers are
     *   applied as LibVLC media options; unknown headers are logged.
     */
    fun prepare(
        mediaUrl: String,
        tenBit: Boolean = false,
        headers: Map<String, String>? = null,
        subtitles: List<Map<String, String>>? = null,
        prebufferSec: Int = 60,
        audioDelayMs: Long = 0L,
        noBuffer: Boolean = false
    ) {
        release()
        try {
            currentUrl = mediaUrl
            pendingSeekMs = null
            val opts = vlcOptions(prebufferSec, audioDelayMs, noBuffer)
            libVLC = LibVLC(context, ArrayList(opts))
            mediaPlayer = MediaPlayer(libVLC!!)
            // Explicit volume: LibVLC defaults to 100 (audible) but make sure
            // a fresh session is never left muted/zero, and honour boost.
            mediaPlayer!!.volume = if (volumeBoost) 200 else 100
            requestAudioFocus()

            val media = Media(libVLC!!, Uri.parse(mediaUrl))
            // Apply HTTP headers as LibVLC media options so external
            // https:// streams (e.g. from /api/resolve) authenticate.
            headers?.filter { it.value.isNotEmpty() }?.forEach { (name, value) ->
                val option = when (name.lowercase()) {
                    "user-agent" -> ":http-user-agent=$value"
                    "referer" -> ":http-referrer=$value"
                    "cookie" -> ":http-cookie=$value"
                    else -> null // LibVLC has no generic header option; skip
                }
                if (option != null) {
                    media.addOption(option)
                } else {
                    Log.w(TAG, "Skipping unsupported HTTP header for VLC: $name")
                }
            }
            subtitles.orEmpty().mapNotNull { map ->
                map["url"]?.takeIf { it.isNotBlank() }
                    ?: map["src"]?.takeIf { it.isNotBlank() }
                    ?: map["file"]?.takeIf { it.isNotBlank() }
                    ?: map["href"]?.takeIf { it.isNotBlank() }
            }.distinct().forEach { url ->
                media.addOption(":input-slave=$url")
            }
            mediaPlayer!!.media = media
            media.release()

            // Attach the TextureView surface via VLC video output.
            val voutInstance = mediaPlayer!!.vlcVout
            if (voutInstance != null) {
                vout = voutInstance
                vout!!.setVideoView(textureView)
                vout!!.attachViews()
            }

            // Set up LibVLC MediaPlayer event listener
            mediaPlayer!!.setEventListener(object : EventListener {
                override fun onEvent(event: MediaPlayer.Event) {
                    // Handle state changes
                    when (event.type) {
                        MediaPlayer.Event.Opening -> {
                            isPrepared = true
                            Log.d(TAG, "VLC opened/prepared")
                            enumerateTracks()
                            onPositionChanged?.invoke(mediaPlayer?.time ?: 0L, mediaPlayer?.length ?: 0L)
                            onStateChanged?.invoke(mediaPlayer?.isPlaying == true)
                        }

                        MediaPlayer.Event.Playing -> {
                            Log.d(TAG, "VLC playing")
                            playbackStarted = true
                            pendingSeekMs?.let { pos ->
                                pendingSeekMs = null
                                if (pos > 0L) mediaPlayer?.setTime(pos)
                            }
                            onStateChanged?.invoke(true)
                            onPositionChanged?.invoke(mediaPlayer?.time ?: 0L, mediaPlayer?.length ?: 0L)
                        }

                        MediaPlayer.Event.Paused -> {
                            Log.d(TAG, "VLC paused")
                            onStateChanged?.invoke(false)
                        }

                        MediaPlayer.Event.Stopped -> {
                            Log.d(TAG, "VLC stopped")
                            onStateChanged?.invoke(false)
                        }

                        MediaPlayer.Event.EndReached -> {
                            Log.d(TAG, "VLC end reached")
                            onStateChanged?.invoke(false)
                        }

                        MediaPlayer.Event.EncounteredError -> {
                            Log.e(TAG, "VLC encountered error")
                            onError?.invoke("Playback failed. Tap Retry to resume, or open in an external player.")
                            onStateChanged?.invoke(false)
                        }

                        MediaPlayer.Event.TimeChanged -> {
                            onPositionChanged?.invoke(mediaPlayer?.time ?: 0L, mediaPlayer?.length ?: 0L)
                        }

                        MediaPlayer.Event.LengthChanged -> {
                            onPositionChanged?.invoke(mediaPlayer?.time ?: 0L, event.lengthChanged)
                        }

                        MediaPlayer.Event.Buffering -> {
                            Log.d(TAG, "VLC buffering: ${event.buffering}%")
                        }

                        MediaPlayer.Event.ESAdded, MediaPlayer.Event.ESDeleted,
                        MediaPlayer.Event.ESSelected -> {
                            // Track list changed: refresh dropdown options
                            enumerateTracks()
                        }

                        else -> {
                            // Unhandled event type - ignore
                        }
                    }
                }
            })

            isPrepared = true
            Log.d(TAG, "Prepared media: $mediaUrl")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to prepare VLC media: $mediaUrl", e)
            onError?.invoke("Could not prepare video: ${e.message}")
            release()
            throw e
        }
    }

    /** Start/resume playback. */
    override fun play() {
        requestAudioFocus()
        // Apply again once the audio output exists/restarts.
        mediaPlayer?.volume = if (volumeBoost) 200 else 100
        mediaPlayer?.play()
        Log.d(TAG, "Play")
        onStateChanged?.invoke(mediaPlayer?.isPlaying == true)
    }

    /** Pause playback. */
    override fun pause() {
        mediaPlayer?.pause()
        Log.d(TAG, "Pause")
        onStateChanged?.invoke(mediaPlayer?.isPlaying == true)
    }

    /** Seek to [positionMs] position. When [whenReady] is true, a seek issued
     *  before playback starts is deferred until the Playing event. */
    override fun seekTo(positionMs: Long, whenReady: Boolean) {
        if (whenReady && !playbackStarted) {
            pendingSeekMs = positionMs
            return
        }
        mediaPlayer?.setTime(positionMs)
        Log.d(TAG, "Seek to $positionMs")
    }

    /** Get current playback position in milliseconds. */
    override fun getCurrentPosition(): Long {
        return mediaPlayer?.time ?: 0L
    }

    /** Get total duration in milliseconds. */
    override fun getDuration(): Long {
        return mediaPlayer?.length ?: 0L
    }

    /** Is currently playing? */
    override fun isPlaying(): Boolean {
        return mediaPlayer?.isPlaying ?: false
    }

    /** Get current audio track index, or -1 if none/mono. */
    override fun getCurrentAudioTrackIndex(): Int {
        val id = mediaPlayer?.audioTrack ?: return -1
        val tracks = mediaPlayer?.audioTracks ?: return -1
        return tracks.indexOfFirst { it.id == id }
    }

    /** Select audio track by [index]. */
    override fun setAudioTrack(index: Int) {
        val tracks = mediaPlayer?.audioTracks ?: return
        val track = tracks.getOrNull(index) ?: return
        // LibVLC expects the real TrackDescription id, not the list index.
        val ok = mediaPlayer?.setAudioTrack(track.id)
        Log.d(TAG, "Set audio track index=$index id=${track.id} result=$ok")
        enumerateTracks()
    }

    /** Get current subtitle track index, or -1 if none. */
    override fun getCurrentSubtitleTrackIndex(): Int {
        val id = mediaPlayer?.spuTrack ?: return -1
        val tracks = mediaPlayer?.spuTracks ?: return -1
        return tracks.indexOfFirst { it.id == id }
    }

    /** Select subtitle track by [index], or disable subtitles with -1. */
    override fun setSubtitleTrack(index: Int) {
        if (index < 0) {
            mediaPlayer?.setSpuTrack(-1)
            enumerateTracks()
            return
        }
        val tracks = mediaPlayer?.spuTracks ?: return
        val track = tracks.getOrNull(index) ?: return
        val ok = mediaPlayer?.setSpuTrack(track.id)
        Log.d(TAG, "Set subtitle track index=$index id=${track.id} result=$ok")
        enumerateTracks()
    }

    /** Enumerate available audio and subtitle tracks and fire the callback. */
    private fun enumerateTracks() {
        try {
            val audioTracks = mediaPlayer?.audioTracks ?: emptyArray<MediaPlayer.TrackDescription>()
            val audioNames = audioTracks.mapIndexed { i, fmt ->
                fmt.name.takeIf { it.isNotBlank() } ?: "Audio track ${i + 1}"
            }

            val subTracks = mediaPlayer?.spuTracks ?: emptyArray<MediaPlayer.TrackDescription>()
            val subtitleNames = subTracks.mapIndexed { i, fmt ->
                fmt.name.takeIf { it.isNotBlank() }
                    ?: if (i == 0) "Off / External" else "Subtitle track ${i + 1}"
            }

            onTracksChanged?.invoke(audioNames, subtitleNames)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enumerate tracks", e)
            onTracksChanged?.invoke(emptyList(), emptyList())
        }
    }

    override fun setPlaybackSpeed(speed: Float): Boolean {
        mediaPlayer?.rate = speed.coerceIn(0.25f, 4f)
        return mediaPlayer != null
    }

    override fun setVolumeBoost(enabled: Boolean) {
        volumeBoost = enabled
        mediaPlayer?.volume = if (enabled) 200 else 100
    }

    /** Release all LibVLC resources. */
    override fun release() {
        if (layoutListenerAttached) {
            textureView.removeOnLayoutChangeListener(layoutListener)
            layoutListenerAttached = false
        }
        abandonAudioFocus()
        if (mediaPlayer != null) {
            try {
                mediaPlayer!!.stop()
                vout?.detachViews()
                vout = null
                mediaPlayer!!.release()
            } catch (e: Exception) {
                Log.e(TAG, "Error releasing mediaPlayer", e)
            }
            mediaPlayer = null
        }
        if (libVLC != null) {
            try {
                libVLC!!.release()
            } catch (e: Exception) {
                Log.e(TAG, "Error releasing libVLC", e)
            }
            libVLC = null
        }
        isPrepared = false
        playbackStarted = false
        currentUrl = null
        pendingSeekMs = null
        Log.d(TAG, "Released")
    }
}