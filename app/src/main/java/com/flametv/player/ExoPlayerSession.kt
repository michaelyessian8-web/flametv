package com.flametv.player

import android.content.Context
import android.net.Uri
import android.util.Log
import android.view.TextureView
import android.view.View
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Request

/**
 * ExoPlayer (Media3) wrapper for primary playback.
 *
 * Handles:
 *   - Media playback from file:// or http/https URLs
 *   - Position seeking (left/right D-pad, seek bars)
 *   - Play / Pause
 *   - Audio track selection (via getAudioTracks/setAudioTrack)
 *   - Subtitle track selection (via getSpuTracks/setSpuTrack)
 *   - Duration / position reporting (via getLength/getTime)
 *   - Error events with actionable messages
 *   - Playback on the TextureView shared with the LibVLC fallback
 *
 * Usage:
 *   val session = ExoPlayerSession(context, textureView)
 *   session.prepare("http://.../video.mkv")
 *   session.play()
 *   session.seekTo(120000)
 *   session.release()
 *
 * Media3 selects available decoders, preferring supported hardware decoders.
 */
class ExoPlayerSession(
    private val context: Context,
    private val textureView: TextureView
) : PlayerController {
    override val backendName: String = "ExoPlayer"

    /** Fit / Fill / Zoom / 16:9 / 4:3, applied centered on the TextureView. */
    var aspectMode: String = "Fit"
        set(value) { field = value; applyAspectFit(textureView.width, textureView.height) }


    private var exoPlayer: ExoPlayer? = null
    private var bandwidthMeter: DefaultBandwidthMeter? = null
    @Volatile
    private var selectedVideoFormat: Format? = null

    /** Measured network throughput in bits/sec (0 = unknown/not measured). */
    override val networkBps: Long get() = bandwidthMeter?.bitrateEstimate ?: 0L

    /** Active video format for the diagnostic HUD (bitrate/resolution/codec). */
    val videoFormat: Format? get() = selectedVideoFormat

    /** Dropped video frames from Media3's decoder counters. */
    val droppedVideoFrames: Int
        get() = exoPlayer?.videoDecoderCounters?.let { counters ->
            counters.ensureUpdated()
            counters.droppedBufferCount
        } ?: 0

    /** CDN hostname of the active resolved stream (for the diagnostic HUD). */
    val activeCdnHost: String
        get() = runCatching {
            Uri.parse(currentMediaUrl).host?.takeIf { it.isNotBlank() } ?: "—"
        }.getOrDefault("—")

    override val bufferedAheadMs: Long
        get() = exoPlayer?.let { (it.bufferedPosition - it.currentPosition).coerceAtLeast(0L) } ?: 0L

    override val prebufferPhase: PrebufferPhase
        get() = _prebufferPhase

    @Volatile
    private var _prebufferPhase: PrebufferPhase = PrebufferPhase.IDLE

    @Volatile
    private var prebufferError: String? = null

    // Adaptive disk-cache read-ahead (prefetchLoop). Best-effort and never on
    // the playback path; cancelled/reset in release().
    private var prefetchUrl: String = ""
    private var prefetchHeaders: Map<String, String>? = null
    private var prefetchPrebufferSec: Int = 120
    private var prefetchContentLength: Long? = null
    private var prefetchProbed: Boolean = false
    private var prefetchCoveredFrom: Long = -1L
    private var prefetchCoveredTo: Long = -1L
    private var prefetchJob: Job? = null
    private val healthExecutor = java.util.concurrent.Executors
        .newSingleThreadScheduledExecutor { r ->
            Thread(r, "flametv-health").apply { isDaemon = true }
        }
    private var healthFuture: java.util.concurrent.Future<*>? = null
    private val prefetchScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var currentMediaUrl: String = ""

    /** Called when position changes (currentMs, durationMs). */
    var onPositionChanged: ((currentMs: Long, durationMs: Long) -> Unit)? = null
    /** Called when play/pause state changes. */
    var onStateChanged: ((isPlaying: Boolean) -> Unit)? = null
    /** Called when buffering state changes. */
    var onBufferingChanged: ((isBuffering: Boolean) -> Unit)? = null
    /** Called on error with actionable message. */
    var onError: ((String) -> Unit)? = null
    /** Called with audio and subtitle track names. */
    var onTracksChanged: ((audioNames: List<String>, subtitleNames: List<String>) -> Unit)? = null

    /** True when the media has audio but no audio track is renderable on
     *  this device. Surround codecs (AC-3/E-AC-3/DTS/TrueHD) are decoded by
     *  the bundled Jellyfin FFmpeg extension in software, so they no longer
     *  count as unsupported and are not forced onto the LibVLC fallback. */
    val hasUnsupportedAudio: Boolean
        get() {
            var sawAudio = false
            val groups = exoPlayer?.currentTracks?.groups ?: return false
            for (group in groups) {
                if (group.type != C.TRACK_TYPE_AUDIO) continue
                for (i in 0 until group.length) {
                    sawAudio = true
                    if (group.isTrackSupported(i)) return false
                }
            }
            return sawAudio
        }

    private val TAG = "ExoPlayerSession"

    private data class AudioTrackCandidate(
        val group: Tracks.Group,
        val trackIndex: Int,
        val score: Int
    )

    private var audioSelectionInProgress = false
    private var userSelectedAudio = false

    private var lastVideoWidth = 0
    private var lastVideoHeight = 0
    private var lastPixelRatio = 1f
    private var volumeBoost = false
    private var pendingSeekMs: Long? = null
    private var layoutListenerAttached = false
    private val layoutListener = View.OnLayoutChangeListener { _, left, top, right, bottom, _, _, _, _ ->
        applyAspectFit(right - left, bottom - top)
    }

    private fun attachLayoutListener() {
        if (!layoutListenerAttached) {
            textureView.addOnLayoutChangeListener(layoutListener)
            layoutListenerAttached = true
        }
    }

    private fun detachLayoutListener() {
        if (layoutListenerAttached) {
            textureView.removeOnLayoutChangeListener(layoutListener)
            layoutListenerAttached = false
        }
    }

    private fun applyAspectFit(viewWidth: Int, viewHeight: Int) {
        val w = if (lastVideoWidth > 0) lastVideoWidth else 1920
        val h = if (lastVideoHeight > 0) lastVideoHeight else 1080
        VideoTransform.apply(textureView, w, h, lastPixelRatio, aspectMode)
    }

    init {
        attachLayoutListener()
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            onStateChanged?.invoke(isPlaying)
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            onBufferingChanged?.invoke(playbackState == Player.STATE_BUFFERING)
            if (playbackState == Player.STATE_READY) {
                pendingSeekMs?.let { pos ->
                    pendingSeekMs = null
                    if (pos > 0L) exoPlayer?.seekTo(pos)
                }
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            if (!audioSelectionInProgress) selectPlayableAudioTrack(tracks)
            enumerateTracks()
            // Track the selected video format for the diagnostic HUD.
            selectedVideoFormat = null
            for (group in tracks.groups) {
                if (group.type != C.TRACK_TYPE_VIDEO) continue
                for (i in 0 until group.length) {
                    if (group.isTrackSelected(i)) {
                        selectedVideoFormat = group.getTrackFormat(i)
                        break
                    }
                }
                if (selectedVideoFormat != null) break
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                lastVideoWidth = videoSize.width
                lastVideoHeight = videoSize.height
                lastPixelRatio = videoSize.pixelWidthHeightRatio
                applyAspectFit(textureView.width, textureView.height)
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            Log.e(TAG, "ExoPlayer playback error", error)
            onError?.invoke("Could not play video: ${error.message}")
        }
    }

    // -------------------------------------------------------------------------
    // Lifecycle / prepare
    // -------------------------------------------------------------------------

    /** Prepare media from [mediaUrl] (local file:// or http/https).
     *  If [headers] is non-empty, they will be applied to the HTTP data source
     *  so external https:// streams (e.g. from /api/resolve) work with
     *  proper authentication/referer headers.
     */
    fun prepare(
        mediaUrl: String,
        headers: Map<String, String>? = null,
        subtitles: List<Map<String, String>>? = null,
        mimeType: String? = null,
        prebufferSec: Int = 120,
        /** When true, keep almost nothing buffered (no disk precache/read-ahead). */
        noBuffer: Boolean = false,
        /** No-rebuffer: large ahead-cushion that keeps filling while playing. */
        noRebuffer: Boolean = false
    ) {
        currentMediaUrl = mediaUrl
        _prebufferPhase = PrebufferPhase.IDLE
        prebufferError = null
        release()
        prefetchUrl = mediaUrl
        prefetchHeaders = headers
        prefetchPrebufferSec = prebufferSec.coerceIn(0, 300)
        prefetchContentLength = null
        prefetchProbed = false
        prefetchCoveredFrom = -1L
        prefetchCoveredTo = -1L
        attachLayoutListener()
        try {
            // Pooled OkHttp transport (15 s connect / 30 s read, backoff on
            // 429/5xx, per-origin Range request cap, private-host routing)
            // wrapped in a strictly bounded 350 MB SimpleCache. Disk read/write
            // hiccups fall back to direct network streaming without a stall.
            val dataSourceFactory = StreamTransport.dataSourceFactory(context, headers)
            val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
            // Bandwidth meter for the diagnostics HUD; the load control is built
            // once below with fixed targets so Media3 never hits the runtime-swap NPE.
            val meter = DefaultBandwidthMeter.Builder(context.applicationContext).build()
            bandwidthMeter = meter
            // Start fast (4 s gate) and sustain an adaptive 25–120 s / 48 MB
            // in-memory cushion (disk read-ahead fills the rest) that keeps
            // filling while playing and on pause; LRU evicts stale chunks.
            // Built once (immutable) so Media3 never hits the runtime-swap NPE.
            val loadControl = StreamLoadControl.create(
                bufferAheadMs = prebufferSec.coerceIn(0, 300) * 1_000L,
                noBuffer = noBuffer,
                noRebuffer = noRebuffer
            )
            // Extension renderers ON as fallback for DTS/TrueHD/AC-3/E-AC-3
            // when MediaCodec cannot handle the format natively.
            val renderersFactory = DefaultRenderersFactory(context)
                .setExtensionRendererMode(
                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                )
                .setEnableDecoderFallback(true)
            val player = ExoPlayer.Builder(context, renderersFactory)
                .setMediaSourceFactory(mediaSourceFactory)
                .setLoadControl(loadControl)
                .setBandwidthMeter(meter)
                .build()
            exoPlayer = player
            startHealthReporting(mediaUrl)
            player.volume = if (volumeBoost) 2f else 1f
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .setUsage(C.USAGE_MEDIA)
                    .build(),
                true
            )
            player.setVideoScalingMode(C.VIDEO_SCALING_MODE_SCALE_TO_FIT)
            player.addListener(playerListener)
            player.setVideoTextureView(textureView)

            val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse(mediaUrl))
            (mimeType?.takeIf { it.isNotBlank() } ?: mimeTypeForFile(mediaUrl))
                ?.let(mediaItemBuilder::setMimeType)
            subtitleConfigurations(subtitles).takeIf { it.isNotEmpty() }
                ?.let(mediaItemBuilder::setSubtitleConfigurations)
            player.setMediaItem(mediaItemBuilder.build())
            player.prepare()
            if (!noBuffer) startPrefetch()
            Log.d(TAG, "Prepared media: $mediaUrl")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to prepare ExoPlayer media: $mediaUrl", e)
            onError?.invoke("Could not prepare video: ${e.message}")
            release()
            throw e
        }
    }

    /** Start/resume playback. */
    override fun play() {
        exoPlayer?.play()
        onStateChanged?.invoke(exoPlayer?.isPlaying == true)
    }

    /** Pop the last prebuffer failure message (if any). */
    fun consumePrebufferError(): String? = prebufferError?.also { prebufferError = null }

    /** One-time initial pre-buffer gate.
     *
     *  [StreamLoadControl] sets bufferForPlaybackMs = 4 s, so calling play()
     *  once holds playback during the first STATE_BUFFERING phase until the
     *  initial buffer is ready and then autoplays. There are no playWhenReady
     *  toggles or re-pause loops: ongoing buffering is handled by the
     *  25–60 s / 48 MB load control.
     *
     *  On a dead/dropped connection the gate fails within ~20 s of no buffer
     *  growth (or the hard deadline) and returns false so PlayerScreen can
     *  fall back to VLC / the next candidate.
     */
    suspend fun prebufferThenPlay(
        thresholdMs: Long = StreamLoadControl.BUFFER_FOR_PLAYBACK_MS.toLong(),
        timeoutMs: Long = 180_000L
    ): Boolean {
        val player = exoPlayer ?: return false
        prebufferError = null
        _prebufferPhase = PrebufferPhase.WAITING
        player.playWhenReady = true
        player.play()

        if (currentMediaUrl.startsWith("file:")) {
            _prebufferPhase = PrebufferPhase.PLAYING
            onStateChanged?.invoke(player.isPlaying)
            return true
        }

        val hardDeadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(60_000L)
        var lastBuffered = -1L
        var lastGrowthMs = System.currentTimeMillis()

        while (true) {
            if (player.playerError != null) {
                prebufferError = player.playerError?.message ?: "Could not play video"
                _prebufferPhase = PrebufferPhase.FAILED
                return false
            }
            if (player.playbackState == Player.STATE_ENDED) {
                prebufferError = "Playback ended before the initial buffer was reached"
                _prebufferPhase = PrebufferPhase.FAILED
                return false
            }

            val bufferedAhead = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0L)
            if (bufferedAhead > lastBuffered) {
                lastBuffered = bufferedAhead
                lastGrowthMs = System.currentTimeMillis()
            }
            if (player.playbackState == Player.STATE_READY && player.isPlaying) {
                _prebufferPhase = PrebufferPhase.PLAYING
                onStateChanged?.invoke(true)
                return true
            }

            val now = System.currentTimeMillis()
            if (now - lastGrowthMs > 20_000L) {
                prebufferError = "Connection dropped before buffering could finish"
                _prebufferPhase = PrebufferPhase.FAILED
                return false
            }
            if (now > hardDeadline) {
                prebufferError = "Could not buffer the initial ${StreamLoadControl.BUFFER_FOR_PLAYBACK_MS / 1000}s of data in time"
                _prebufferPhase = PrebufferPhase.FAILED
                return false
            }
            delay(250L)
        }
    }

    // -------------------------------------------------------------------------
    // Adaptive prefetch (disk-cache read-ahead)
    // -------------------------------------------------------------------------

    private fun startPrefetch() {
        if (prefetchJob?.isActive == true) return
        prefetchJob = prefetchScope.launch { prefetchLoop() }
    }

    private suspend fun prefetchLoop() {
        while (true) {
            val player = exoPlayer ?: return
            val url = prefetchUrl
            if (url.isEmpty() || url.startsWith("file:")) {
                delay(1_000L)
                continue
            }
            // Guard against the player being released mid-iteration (otherwise
            // player.playbackState throws IllegalStateException on a released
            // ExoPlayer and crashes the prefetch coroutine).
            var paused = false
            var dur = 0L
            var pos = 0L
            var bufAhead = 0L
            try {
                if (player.playbackState != Player.STATE_READY) {
                    delay(1_000L)
                    continue
                }
                val playing = player.isPlaying
                paused = !playing && !player.playWhenReady
                // Keep buffering both while playing and while the user has
                // paused, so resume does not wait for the network again.
                if (!playing && !paused) {
                    delay(1_000L)
                    continue
                }
                dur = player.duration
                if (dur <= 0L) {
                    delay(1_000L)
                    continue
                }
                pos = player.currentPosition
                bufAhead = (player.bufferedPosition - pos).coerceAtLeast(0L)
            } catch (e: IllegalStateException) {
                delay(1_000L)
                continue
            }
            val duration = dur
            val bufferedAhead = bufAhead
            val desiredAheadMs =
                (prefetchPrebufferSec * 1_000L + 30_000L).coerceAtMost(300_000L)
            if (bufferedAhead >= desiredAheadMs) {
                delay(3_000L)
                continue
            }
            val total = contentLengthFor(url, prefetchHeaders)
            if (total <= 0L) {
                // No Content-Length (chunked/live stream): the load control is
                // the only cushion available; there is no time->byte mapping.
                delay(2_000L)
                continue
            }
            val margin = total / 50L // 2% slack for index/VFR drift
            val playheadBytes = (total * pos / duration).coerceIn(0L, total)
            val desiredBytes =
                (total * (pos + desiredAheadMs) / duration).coerceIn(0L, total)
            val from = (playheadBytes - margin).coerceAtLeast(0L)
            val to = (desiredBytes + margin).coerceAtMost(total)
            if (to <= from) {
                delay(2_000L)
                continue
            }
            // Skip the already-prefetched prefix of the window. The player's
            // bufferedPosition does not include disk-only prefetch, so without
            // this the loop would re-read the same bytes forever while paused.
            val hasPrefix = prefetchCoveredFrom in 0..from &&
                prefetchCoveredTo > from
            if (hasPrefix && prefetchCoveredTo >= to) {
                delay(if (paused) 2_000L else 1_500L)
                continue
            }
            val fetchFrom = if (hasPrefix) prefetchCoveredTo else from
            // Chunk by measured bandwidth so a slow link isn't hammered and a
            // fast link fills the cushion quickly.
            val bps = bandwidthMeter?.bitrateEstimate ?: 0L
            val chunk = when {
                bps >= 6_000_000L -> 16L * 1024 * 1024
                bps >= 2_000_000L -> 8L * 1024 * 1024
                else -> 4L * 1024 * 1024
            }.coerceAtMost(to - fetchFrom)
            val targetTo = minOf(to, fetchFrom + chunk)
            val startedMs = System.currentTimeMillis()
            val ok = StreamTransport.prefetchBytes(
                context, url, prefetchHeaders, fetchFrom, targetTo
            )
            if (ok) {
                if (hasPrefix) {
                    prefetchCoveredTo = maxOf(prefetchCoveredTo, targetTo)
                } else {
                    prefetchCoveredFrom = fetchFrom
                    prefetchCoveredTo = targetTo
                }
            }
            val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
            // Cap prefetch at ~1.5x realtime so a fast link doesn't saturate
            // and a tight link stays playable.
            val fetched = targetTo - fetchFrom
            val realtimeMs = if (bps > 0L) (fetched * 1500L) / bps else elapsedMs + 1_500L
            delay(maxOf(500L, (realtimeMs - elapsedMs).coerceAtLeast(0L)))
        }
    }

    /** Content-Length of [url] (cached per media), or 0 if unknown. Probed at
     *  most once per media so chunked/live streams don't re-HEAD every loop. */
    private fun contentLengthFor(url: String, headers: Map<String, String>?): Long {
        prefetchContentLength?.let { return it }
        if (prefetchProbed) return 0L
        prefetchProbed = true
        val length = runCatching { probeContentLength(url, headers) }.getOrDefault(-1L)
        if (length > 0L) prefetchContentLength = length
        return length
    }

    /** HEAD, falling back to a 1-byte ranged GET (Content-Range exposes the
     *  total) only when the server doesn't implement HEAD. */
    private fun probeContentLength(url: String, headers: Map<String, String>?): Long {
        val builder = Request.Builder().url(url)
        headers?.forEach { (name, value) -> builder.addHeader(name, value) }
        val client = StreamTransport.httpClient
        client.newCall(builder.head().build()).execute().use { response ->
            if (response.isSuccessful) {
                val length = response.body?.contentLength() ?: -1L
                // A 200 without Content-Length is chunked: no static size.
                return if (length > 0L) length else -1L
            }
            if (response.code != 405 && response.code != 501) return -1L
        }
        client.newCall(builder.header("Range", "bytes=0-0").build()).execute().use { response ->
            val total = response.header("Content-Range")
                ?.substringAfterLast('/')
                ?.trim()
                ?.toLongOrNull() ?: -1L
            return if (total > 0L) total else -1L
        }
    }

    /** Pause playback. */
    override fun pause() {
        exoPlayer?.pause()
        onStateChanged?.invoke(exoPlayer?.isPlaying == true)
    }

    /** Seek to [positionMs] position. When [whenReady] is true, a seek issued
     *  before the player reaches READY is deferred until then (preroll seeks
     *  before READY are silently dropped by Media3). */
    override fun seekTo(positionMs: Long, whenReady: Boolean) {
        val player = exoPlayer
        if (player == null) {
            pendingSeekMs = positionMs
            return
        }
        if (whenReady && player.playbackState != Player.STATE_READY) {
            pendingSeekMs = positionMs
        } else {
            player.seekTo(positionMs)
        }
    }

    /** Get current playback position in milliseconds. */
    override fun getCurrentPosition(): Long {
        return exoPlayer?.currentPosition ?: 0L
    }

    /** Get total duration in milliseconds. */
    override fun getDuration(): Long {
        return exoPlayer?.duration ?: 0L
    }

    /** Is currently playing? */
    override fun isPlaying(): Boolean {
        return exoPlayer?.isPlaying ?: false
    }

    /** Get current audio track index, or -1 if none/mono. */
    override fun getCurrentAudioTrackIndex(): Int {
        return audioTrackEntries().indexOfFirst { (group, trackIndex) ->
            group.isTrackSelected(trackIndex)
        }
    }

    /** Select audio track by [index]. */
    override fun setAudioTrack(index: Int) {
        val player = exoPlayer ?: return
        val (group, trackIndex) = audioTrackEntries().getOrNull(index) ?: return
        userSelectedAudio = true
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
            .build()
        enumerateTracks()
    }

    /** Ensure a renderer-supported audio track is selected. Media3 usually
     *  picks one, but some direct cloud files expose only unsupported tracks
     *  or start with no audio selection. Prefer AAC / stereo (<= 2 channels)
     *  when available, then fall back to any supported surround track (which
     *  the FFmpeg extension can decode). */
    private fun selectPlayableAudioTrack(tracks: Tracks) {
        if (userSelectedAudio) return
        val player = exoPlayer ?: return
        val supported = mutableListOf<AudioTrackCandidate>()
        var selectedSupported = false
        var selectedScore = -1
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO) continue
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val format = group.getTrackFormat(i)
                val mime = format.sampleMimeType?.lowercase(Locale.ROOT)
                val isAac = mime == MimeTypes.AUDIO_AAC.lowercase(Locale.ROOT)
                val isStereo = format.channelCount in 1..2
                var score = 0
                if (isAac) score += 2
                if (isStereo) score += 1
                supported += AudioTrackCandidate(group, i, score)
                if (group.isTrackSelected(i)) {
                    selectedSupported = true
                    selectedScore = score
                }
            }
        }
        if (supported.isEmpty()) return
        val preferred = supported.maxByOrNull { it.score } ?: return
        if (preferred.group.isTrackSelected(preferred.trackIndex)) return
        if (selectedSupported && selectedScore >= preferred.score) return
        audioSelectionInProgress = true
        try {
            player.trackSelectionParameters = player.trackSelectionParameters
                .buildUpon()
                .setOverrideForType(
                    TrackSelectionOverride(
                        preferred.group.mediaTrackGroup,
                        preferred.trackIndex
                    )
                )
                .build()
            Log.d(TAG, "Auto-selected supported audio track ${preferred.trackIndex} (score=${preferred.score})")
        } catch (e: Exception) {
            Log.w(TAG, "Could not auto-select audio track", e)
        } finally {
            audioSelectionInProgress = false
        }
    }

    /** Get current subtitle track index, or -1 if none. */
    override fun getCurrentSubtitleTrackIndex(): Int {
        return textTrackEntries().indexOfFirst { (group, trackIndex) ->
            group.isTrackSelected(trackIndex)
        }
    }

    /** Select subtitle track by [index], or disable subtitles with -1. */
    override fun setSubtitleTrack(index: Int) {
        val player = exoPlayer ?: return
        val builder = player.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, index < 0)
        if (index >= 0) {
            val (group, trackIndex) = textTrackEntries().getOrNull(index) ?: return
            builder.setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, trackIndex))
        }
        player.trackSelectionParameters = builder.build()
        enumerateTracks()
    }

    /** Enumerate available audio and subtitle tracks and fire the callback. */
    private fun enumerateTracks() {
        try {
            val audioNames = audioTrackEntries().mapIndexed { index, (group, trackIndex) ->
                val format = group.getTrackFormat(trackIndex)
                val label = format.label?.takeIf { it.isNotBlank() }
                val lang = format.language?.takeIf { it.isNotBlank() }
                when {
                    label != null && lang != null && !label.contains(lang, ignoreCase = true) ->
                        "$label ($lang)"
                    label != null -> label
                    lang != null -> "Audio track ${index + 1} ($lang)"
                    else -> "Audio track ${index + 1}"
                }
            }
            val subtitleNames = textTrackEntries().mapIndexed { index, (group, trackIndex) ->
                val format = group.getTrackFormat(trackIndex)
                format.label?.takeIf { it.isNotBlank() }
                    ?: format.language?.takeIf { it.isNotBlank() }
                    ?: "Subtitle track ${index + 1}"
            }
            onTracksChanged?.invoke(audioNames, subtitleNames)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to enumerate tracks", e)
            onTracksChanged?.invoke(emptyList(), emptyList())
        }
    }

    override fun setPlaybackSpeed(speed: Float): Boolean {
        val player = exoPlayer ?: return false
        player.playbackParameters = PlaybackParameters(speed.coerceIn(0.25f, 4f))
        return true
    }

    override fun setVolumeBoost(enabled: Boolean) {
        volumeBoost = enabled
        exoPlayer?.volume = if (enabled) 2f else 1f
    }

    /** Report buffer health to the host so it can prefetch ahead (split-load catch-up). */
    private fun startHealthReporting(mediaUrl: String) {
        if (!mediaUrl.contains("/stream/")) return
        val uri = android.net.Uri.parse(mediaUrl)
        val origin = "${uri.scheme}://${uri.authority}"
        val segs = uri.pathSegments
        val sid = if (segs.size >= 2 && segs[0] == "stream") segs[1] else ""
        if (sid.isEmpty()) return
        stopHealthReporting()
        healthFuture = healthExecutor.scheduleWithFixedDelay({
            try {
                val p = exoPlayer ?: return@scheduleWithFixedDelay
                // Report while paused too so the host keeps the torrent
                // frontier fed during a pause.
                if (p.playbackState != Player.STATE_READY) return@scheduleWithFixedDelay
                val pos = p.currentPosition
                val dur = p.duration
                val buf = (p.bufferedPosition - p.currentPosition).coerceAtLeast(0)
                val body = org.json.JSONObject().apply {
                    put("sid", sid)
                    put("bufferedMs", buf)
                    put("positionMs", pos)
                    put("durationMs", if (dur == androidx.media3.common.C.TIME_UNSET) 0L else dur)
                    put("level", if (buf > 60_000) 3 else if (buf > 20_000) 2 else if (buf > 5_000) 1 else 0)
                    put("draining", buf < 15_000)
                }.toString()
                val conn = java.net.URL("$origin/api/stream/health?sid=$sid")
                    .openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray()) }
                conn.responseCode
                conn.disconnect()
            } catch (e: Exception) { /* telemetry best-effort */ }
        }, 5, 5, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun stopHealthReporting() {
        healthFuture?.cancel(false)
        healthFuture = null
    }

    /** Release all ExoPlayer resources. */
    override fun release() {
        // Stop background work BEFORE releasing the player so they don't touch a
        // released ExoPlayer (which throws IllegalStateException).
        prefetchJob?.cancel()
        prefetchJob = null
        stopHealthReporting()
        exoPlayer?.let { player ->
            try {
                player.clearVideoTextureView(textureView)
                player.removeListener(playerListener)
                player.release()
            } catch (e: Exception) {
                Log.e(TAG, "Error releasing ExoPlayer", e)
            }
        }
        exoPlayer = null
        bandwidthMeter = null
        selectedVideoFormat = null
        pendingSeekMs = null
        _prebufferPhase = PrebufferPhase.IDLE
        prebufferError = null
        prefetchUrl = ""
        prefetchHeaders = null
        prefetchContentLength = null
        prefetchProbed = false
        prefetchCoveredFrom = -1L
        prefetchCoveredTo = -1L
        audioSelectionInProgress = false
        userSelectedAudio = false
        detachLayoutListener()
        Log.d(TAG, "Released")
    }

    /** Determine MIME type from file URL/path for proper ExoPlayer configuration. */
    private fun mimeTypeForFile(mediaUrl: String): String? {
        return when (Uri.parse(mediaUrl).lastPathSegment?.substringAfterLast('.', "")?.lowercase()) {
            "mkv", "mka" -> "video/x-matroska"
            "mp4", "m4v", "m4a" -> "video/mp4"
            "avi" -> "video/x-msvideo"
            "webm" -> "video/webm"
            "mov" -> "video/quicktime"
            "3gp", "3g2" -> "video/3gpp"
            "ts", "mts", "m2ts" -> "video/mp2t"
            "mpg", "mpeg", "m2v" -> "video/mpeg"
            "wmv", "asf" -> "video/x-ms-wmv"
            "flv", "f4v" -> "video/x-flv"
            "ogv", "ogg" -> "video/ogg"
            "nzb" -> "application/x-nzb"
            "vob" -> "video/mp2t"
            else -> null
        }
    }

    private fun audioTrackEntries(): List<Pair<Tracks.Group, Int>> {
        return exoPlayer?.currentTracks?.groups.orEmpty().flatMap { group ->
            if (group.type != C.TRACK_TYPE_AUDIO) return@flatMap emptyList()
            (0 until group.length)
                .filter { group.isTrackSupported(it) }
                .map { trackIndex -> group to trackIndex }
        }
    }

    private fun textTrackEntries(): List<Pair<Tracks.Group, Int>> {
        return exoPlayer?.currentTracks?.groups.orEmpty().flatMap { group ->
            if (group.type != C.TRACK_TYPE_TEXT) return@flatMap emptyList()
            (0 until group.length)
                .filter { group.isTrackSupported(it) }
                .map { trackIndex -> group to trackIndex }
        }
    }

    /** Build side-loaded subtitle configurations from /api/resolve maps. */
    private fun subtitleConfigurations(
        subtitles: List<Map<String, String>>?
    ): List<MediaItem.SubtitleConfiguration> {
        return subtitles.orEmpty().mapNotNull { map ->
            val url = map["url"]?.takeIf { it.isNotBlank() }
                ?: map["src"]?.takeIf { it.isNotBlank() }
                ?: map["file"]?.takeIf { it.isNotBlank() }
                ?: map["href"]?.takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            val label = map["label"] ?: map["name"] ?: map["title"].orEmpty()
            val language = map["language"] ?: map["lang"].orEmpty()
            val mime = map["mimeType"]?.takeIf { it.isNotBlank() }
                ?: map["mime"]?.takeIf { it.isNotBlank() }
                ?: map["type"]?.takeIf { it.isNotBlank() }
                ?: subtitleMimeForUrl(url)
                ?: "application/x-subrip"
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(url))
                .setMimeType(mime)
                .apply {
                    if (label.isNotBlank()) setLabel(label)
                    if (language.isNotBlank()) setLanguage(language)
                }
                .build()
        }.distinctBy { it.uri.toString() }
    }

    private fun subtitleMimeForUrl(url: String): String? {
        val ext = Uri.parse(url).lastPathSegment
            ?.substringAfterLast('.', "")
            ?.lowercase()
        return when (ext) {
            "vtt" -> "text/vtt"
            "srt" -> "application/x-subrip"
            "ass", "ssa" -> "text/x-ssa"
            "ttml", "xml" -> "application/ttml+xml"
            else -> null
        }
    }
}