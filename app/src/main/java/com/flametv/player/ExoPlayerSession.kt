package com.flametv.player

import android.content.Context
import android.net.Uri
import android.util.Log
import android.view.TextureView
import android.view.View
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import com.flametv.player.AdaptiveLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import java.util.Locale
import kotlinx.coroutines.delay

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
    private var adaptiveLoadControl: AdaptiveLoadControl? = null
    @Volatile
    private var measuredNetworkBps: Long = 0L
    @Volatile
    private var measuredVideoBitrate: Long = 0L

    override val bufferedAheadMs: Long
        get() = exoPlayer?.let { (it.bufferedPosition - it.currentPosition).coerceAtLeast(0L) } ?: 0L

    override val prebufferPhase: PrebufferPhase
        get() = _prebufferPhase

    @Volatile
    private var _prebufferPhase: PrebufferPhase = PrebufferPhase.IDLE

    @Volatile
    private var prebufferError: String? = null

    @Volatile
    private var currentMediaUrl: String = ""

    override val networkBps: Long
        get() = measuredNetworkBps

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
            // Adaptive buffer: extract video bitrate from the selected track
            // and update the load control targets.
            var videoBitrate = 0L
            for (group in tracks.groups) {
                if (group.type != C.TRACK_TYPE_VIDEO) continue
                for (i in 0 until group.length) {
                    if (group.isTrackSelected(i)) {
                        val fmt = group.getTrackFormat(i)
                        if (fmt.bitrate > 0) videoBitrate = fmt.bitrate.toLong()
                    }
                }
            }
            if (videoBitrate > 0) {
                measuredVideoBitrate = videoBitrate
                adaptiveLoadControl?.update(measuredVideoBitrate, measuredNetworkBps)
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
        prebufferSec: Int = 60
    ) {
        currentMediaUrl = mediaUrl
        _prebufferPhase = PrebufferPhase.IDLE
        prebufferError = null
        release()
        attachLayoutListener()
        try {
            // HttpDataSource with cross-protocol redirects + browser UA;
            // custom request headers (Referer/Authorization/Cookie/UA from
            // /api/resolve) go through setDefaultRequestProperties.
            val httpFactory = DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15_000)
                .setReadTimeoutMs(30_000)
                .setUserAgent("FlameTV/1.6.21 (Android; FlameTV)")
            if (headers != null && headers.isNotEmpty()) {
                httpFactory.setDefaultRequestProperties(headers)
            }
            // DefaultDataSource picks the right transport per URI scheme, so
            // local file:// playback works instead of forcing every source
            // through DefaultHttpDataSource (which threw ClassCastException).
            val dataSourceFactory: DataSource.Factory =
                DefaultDataSource.Factory(context, httpFactory)
            // Configure Media3 media source factory with the data source factory,
            // so that .m3u8 adaptive streams (HLS) select the correct demuxer.
            val mediaSourceFactory = DefaultMediaSourceFactory(dataSourceFactory)
            // Keep [prebufferSec] (60s by default) buffered ahead, and keep
            // loading while paused all the way to end-of-stream. Start fast
            // (and recover from a network hiccup fast) instead of waiting for
            // the entire read-ahead target: cached cloud/TorBox streams should
            // play through immediately while still filling the 60s cushion.
            // No video bytes are written to disk on the TV: cap the target
            // buffer bytes to 150MB (fits within ~384MB heap growth limit)
            // and cap max buffered duration to 120s to prevent OOM.
            val loadControl = AdaptiveLoadControl()
             adaptiveLoadControl = loadControl
            // Prefer extension renderers so the Jellyfin FFmpeg audio renderer
            // decodes AC-3/E-AC-3/DTS/TrueHD/etc. to PCM in software instead
            // of MediaCodec claiming a passthrough route that outputs silence.
            val renderersFactory = DefaultRenderersFactory(context)
                .setExtensionRendererMode(
                    DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                )
                .setEnableDecoderFallback(true)
            val player = ExoPlayer.Builder(context, renderersFactory)
                .setMediaSourceFactory(mediaSourceFactory)
                .setLoadControl(loadControl)
                .build()
            exoPlayer = player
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
            player.addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
                override fun onBandwidthEstimate(
                    eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                    totalLoadTimeMs: Int,
                    totalBytesLoaded: Long,
                    bandwidthEstimate: Long
                ) {
                    if (bandwidthEstimate > 0) {
                        measuredNetworkBps = bandwidthEstimate
                        // Re-evaluate buffer with new bandwidth estimate
                        adaptiveLoadControl?.update(measuredVideoBitrate, measuredNetworkBps)
                    }
                }
            })
            player.setVideoTextureView(textureView)

            val mediaItemBuilder = MediaItem.Builder().setUri(Uri.parse(mediaUrl))
            (mimeType?.takeIf { it.isNotBlank() } ?: mimeTypeForFile(mediaUrl))
                ?.let(mediaItemBuilder::setMimeType)
            subtitleConfigurations(subtitles).takeIf { it.isNotEmpty() }
                ?.let(mediaItemBuilder::setSubtitleConfigurations)
            player.setMediaItem(mediaItemBuilder.build())
            player.prepare()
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
     *  Prepares media (already done via [prepare]) and waits until at least
     *  [thresholdMs] of data is buffered ahead (or the whole file for small
     *  files) before allowing playback to start. Returns true on success.
     *  On a dead/dropped connection the gate fails within ~20s (no progress)
     *  and returns false with a message in [consumePrebufferError].
     */
    suspend fun prebufferThenPlay(
        thresholdMs: Long,
        timeoutMs: Long = 180_000L
    ): Boolean {
        val player = exoPlayer ?: return false
        if (currentMediaUrl.startsWith("file:")) {
            _prebufferPhase = PrebufferPhase.PLAYING
            player.playWhenReady = true
            player.play()
            onStateChanged?.invoke(player.isPlaying)
            return true
        }
        prebufferError = null
        _prebufferPhase = PrebufferPhase.WAITING

        val effectiveThreshold = thresholdMs.coerceAtLeast(1_000L)
        adaptiveLoadControl?.setInitialPlaybackThresholdMs(effectiveThreshold)
        player.playWhenReady = true
        player.play()

        val hardDeadline = System.currentTimeMillis() + timeoutMs.coerceAtLeast(60_000L)
        var lastBuffered = -1L
        var lastGrowthMs = System.currentTimeMillis()
        var durationKnown = false
        var toggled = false

        while (true) {
            val duration = player.duration
            val bufferedAhead = (player.bufferedPosition - player.currentPosition).coerceAtLeast(0L)

            if (duration > 0 && duration != C.TIME_UNSET && duration != C.TIME_END_OF_STREAM) {
                if (!durationKnown) {
                    durationKnown = true
                    adaptiveLoadControl?.setDurationMs(duration)
                    adaptiveLoadControl?.update(measuredVideoBitrate, measuredNetworkBps)
                    val capped = effectiveThreshold.coerceAtMost(duration)
                    adaptiveLoadControl?.setInitialPlaybackThresholdMs(capped)
                    // Force re-evaluation against the (possibly lower) threshold.
                    player.playWhenReady = false
                    player.playWhenReady = true
                }
            }

            if (player.playerError != null) {
                prebufferError = player.playerError?.message ?: "Could not play video"
                _prebufferPhase = PrebufferPhase.FAILED
                return false
            }

            if (player.playWhenReady) {
                if (bufferedAhead != lastBuffered) {
                    lastBuffered = bufferedAhead
                    lastGrowthMs = System.currentTimeMillis()
                }
                val done = player.playbackState == Player.STATE_READY &&
                    (bufferedAhead >= effectiveThreshold ||
                        (durationKnown && bufferedAhead >= duration))
                if (done) {
                    if (!toggled) {
                        toggled = true
                        player.playWhenReady = false
                        player.playWhenReady = true
                    }
                    if (player.isPlaying) {
                        _prebufferPhase = PrebufferPhase.PLAYING
                        onStateChanged?.invoke(true)
                        return true
                    }
                    // Give the player a short moment to transition to PLAYING.
                    if (System.currentTimeMillis() - lastGrowthMs > 3_000L) {
                        _prebufferPhase = PrebufferPhase.PLAYING
                        onStateChanged?.invoke(player.isPlaying)
                        return true
                    }
                }
            }

            if (player.playbackState == Player.STATE_ENDED) {
                prebufferError = "Playback ended before the initial buffer was reached"
                _prebufferPhase = PrebufferPhase.FAILED
                return false
            }

            val now = System.currentTimeMillis()
            if (now - lastGrowthMs > 20_000L) {
                prebufferError = "Connection dropped before buffering could finish"
                _prebufferPhase = PrebufferPhase.FAILED
                return false
            }
            if (now > hardDeadline) {
                prebufferError = "Could not buffer ${effectiveThreshold / 1000}s of data in time"
                _prebufferPhase = PrebufferPhase.FAILED
                return false
            }

            delay(250L)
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

    /** Release all ExoPlayer resources. */
    override fun release() {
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
        pendingSeekMs = null
         measuredVideoBitrate = 0L
         measuredNetworkBps = 0L
        _prebufferPhase = PrebufferPhase.IDLE
        prebufferError = null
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