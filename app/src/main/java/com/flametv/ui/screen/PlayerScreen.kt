package com.flametv.ui.screen

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.media.AudioManager
import android.view.WindowManager
import java.util.Locale
import java.net.URLDecoder
import android.net.Uri
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.focusable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.platform.LocalContext
import android.app.PictureInPictureParams
import android.util.Rational
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flametv.data.database.MediaItemEntity
import com.flametv.data.network.TorBoxClient
import com.flametv.data.parser.TorrentFilenameParser
import com.flametv.player.StreamCandidate
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.nextEpisodeAfter
import com.flametv.ui.nextTorboxEpisode
import com.flametv.ui.torboxRefFromUrl
import com.flametv.ui.tvActivate
import com.flametv.ui.player.PlaybackErrorMapper
import com.flametv.ui.player.PlaybackErrorOverlay
import com.flametv.ui.player.PlaybackErrorUiState
import com.flametv.ui.player.PlaybackStatusBanner
import com.flametv.ui.player.PlayerOptionsSheet
import com.flametv.data.repository.PlayerSettingsRepository
import com.flametv.player.PlayerController
import com.flametv.player.PlaybackStateUtils
import com.flametv.ui.component.TvDropdownItem
import com.flametv.ui.component.TvDropdownMenu
import java.io.File
import kotlin.math.roundToInt
import com.flametv.player.ExoPlayerSession
import com.flametv.player.PrebufferPhase
import com.flametv.player.StreamLoadControl
import com.flametv.player.StreamTransport
import com.flametv.player.isEnglishTrack
import com.flametv.ui.screen.VlcPlaybackSession

/** English is always forced on multi-language videos: pick the first English
 *  audio/subtitle track, or -1 when the file has no English track (in which
 *  case the player keeps its default rather than failing to start).
 *  Auto-skip of opening credits/recaps is intentionally off. */
private fun forcedEnglishTrackIndex(names: List<String>): Int =
    names.indexOfFirst { isEnglishTrack(it) }

/** Show the Up Next card this close to the end (closing credits). */
private const val CREDITS_WINDOW_MS = 120_000L

/** Stall timeout before auto-fallback to the next source candidate. */
private const val STALL_TIMEOUT_MS = 25_000L
/** Longer timeout while the initial pre-buffer is still filling. */
private const val PREBUFFER_STALL_TIMEOUT_MS = 180_000L
/** Polling interval for the optional playback diagnostics HUD. */
private const val HUD_POLL_MS = 1_000L

/** YouTube red accent for the player controls. */
private val YouTubeRed = Color(0xFFFF0000)
private val YouTubeRedDim = Color(0xFFCC0000)

/**
 * Single-active-player registry: only one player session may stream at a
 * time across the whole app. Claiming a slot releases the previous
 * player first, so opening a new title (or an Up Next episode) closes
 * the old stream — LAN sockets and player slots included —
 * instead of letting two instances overlap.
 */
private object ActivePlayerRegistry {
    @Volatile private var current: Any? = null
    @Volatile private var owner: Any? = null

    private fun releaseSession(session: Any?) {
        when (session) {
            is ExoPlayerSession -> session.release()
            is VlcPlaybackSession -> session.release()
        }
    }

    @Synchronized
    fun claim(session: Any?, token: Any) {
        val prev = current
        if (prev === session && owner === token) return
        if (prev != null && prev !== session) {
            releaseSession(prev)
        }
        current = session
        owner = token
    }

    @Synchronized
    fun release(session: Any?, token: Any) {
        if (current === session && owner === token) {
            current = null
            owner = null
        }
    }
}

/**
 * Offline playback on the phone host: if a library file downloaded by
 * the autodownloader exists in the shared library folder
 * (/storage/emulated/0/FlameTV), return it so the player can open it
 * directly with file:// - no media server, no Wi-Fi, no LAN hairpin.
 * Play-now stream URLs (/stream/...) never match a library file, so
 * transient streams are unaffected. On a TV there are no local files
 * and this always returns null (server playback as before).
 */
private fun localLibraryFile(url: String, fileName: String): File? {
    val roots = listOf(File("/storage/emulated/0/FlameTV"), File("/sdcard/FlameTV"))
    val rel = runCatching {
        URLDecoder.decode(Uri.parse(url).path.orEmpty().trimStart('/'), "UTF-8")
    }.getOrDefault("")
    val names = LinkedHashSet<String>()
    if (fileName.isNotBlank()) names += fileName
    if (rel.isNotBlank()) {
        names += rel
        names += rel.substringAfterLast('/')
    }

    fun resolveInRoot(rootFile: File, name: String): File? {
        val clean = name.trim().trimStart('/')
        if (clean.isBlank()) return null
        for (candidate in listOf(File(rootFile, clean), File(rootFile, clean.substringAfterLast('/')))) {
            val c = runCatching { candidate.canonicalFile }.getOrNull() ?: continue
            val rootPath = rootFile.path + File.separator
            if (c.path.startsWith(rootPath) && c.isFile && c.length() > 0) return c
        }
        return null
    }

    // Prefer a pre-converted compatible copy when present (same folder).
    for (root in roots) {
        val rootFile = runCatching { root.canonicalFile }.getOrNull() ?: continue
        val rootPath = rootFile.path + File.separator
        for (name in names) {
            val clean = name.trim().trimStart('/')
            if (clean.isBlank()) continue
            val base = clean.substringAfterLast('/').substringBeforeLast('.', clean.substringAfterLast('/'))
            val compat = "$base.compatible.mp4"
            val hit = resolveInRoot(rootFile, compat)
                ?: rootFile.listFiles()?.firstOrNull {
                    it.isFile && it.length() > 0 && it.name.equals(compat, ignoreCase = true)
                }
            if (hit != null) {
                val c = runCatching { hit.canonicalFile }.getOrNull() ?: hit
                if (c.path.startsWith(rootPath)) return c
            }
        }
    }

    for (root in roots) {
        val rootFile = runCatching { root.canonicalFile }.getOrNull() ?: continue
        val rootPath = rootFile.path + File.separator
        for (name in names) {
            val hit = resolveInRoot(rootFile, name)
            if (hit != null) return hit
        }
        // Last resort: case-insensitive basename match in root (handles
        // URL/name mismatches from different server encodings).
        val base = (fileName.ifBlank { rel.substringAfterLast('/') }).trim()
        if (base.isNotBlank()) {
            val match = rootFile.listFiles()?.firstOrNull {
                it.isFile && it.length() > 0 && it.name.equals(base, ignoreCase = true)
            }
            if (match != null) {
                val c = runCatching { match.canonicalFile }.getOrNull() ?: match
                if (c.path.startsWith(rootPath)) return c
            }
        }
    }
    // Absolute file:// or plain path already pointing at an existing file.
    val direct = runCatching {
        val p = Uri.parse(url).path?.takeIf { url.startsWith("file://") }
        if (p != null) File(p) else null
    }.getOrNull()
    if (direct != null && direct.isFile && direct.length() > 0) return direct
    return null
}

/** Detects 10-bit / HDR10 video content from a filename or URL. */
private fun isTenBitContent(url: String, fileName: String): Boolean {
    val text = (url + " " + fileName).lowercase()
    return when {
        text.contains("10bit") || text.contains("10-bit") || text.contains("10_bit") -> true
        text.contains("hdr10") || text.contains("hdr10+") || text.contains("dolby vision") || text.contains("dv") -> true
        (text.contains("x265") || text.contains("h.265") || text.contains("h265") || text.contains("hevc")) &&
            (text.contains("2160p") || text.contains("4k") || text.contains("uhd")) -> true
        text.contains("av1") || text.contains("av1 ") -> true
        else -> false
    }
}

/** Format milliseconds as MM:SS (or H:MM:SS for an hour or more). */
private fun timeText(ms: Long): String {
    val total = ms.coerceAtLeast(0L)
    val hours = total / 3_600_000
    val mins = (total % 3_600_000) / 60_000
    val secs = ((total % 60_000) / 1_000).coerceAtLeast(0)
    return if (hours > 0) "$hours:${String.format("%02d", mins)}:${String.format("%02d", secs)}"
        else "$mins:${String.format("%02d", secs)}"
}

/**
 * Full-screen ExoPlayer / VLC playback. The player is chosen automatically:
 * ExoPlayer (Media3, hardware decode, best Range/seek) is tried first; if it
 * cannot prepare the video, LibVLC (software / every-codec fallback) is used.
 * No user-facing player picker - the app picks whichever one will return
 * playback.
 *
 * Controls are YouTube-inspired: minimal, auto-hiding, with a centre play
 * button when paused and a bottom progress/seek bar that appears on any
 * interaction and fades after ~3s idle.
 *
 * D-pad: Left/Right = seek -/+10s, Center = play/pause, VolumeUp/Down =
 * volume. Touch: anywhere shows the controls; centre tap toggles play/pause.
 * The screen is kept awake (FLAG_KEEP_SCREEN_ON) while this screen is open.
 */
@Composable
fun PlayerScreen(
    viewModel: LibraryViewModel,
    itemId: Int,
    onExit: () -> Unit,
    onPlayNext: (Int) -> Unit,
    /** TorBox cloud next episode (transient item, not a Room row). */
    onPlayNextTorbox: (TorBoxClient.TorBoxItem) -> Unit = {},
    /** True = ignore saved position and start at 0 (Details "Restart"). */
    startFromBeginning: Boolean = false,
    /** Play-now stream: an in-memory item that is never stored in Room. */
    itemOverride: MediaItemEntity? = null
) {
    val context = LocalContext.current
    val pipActivity = context as? android.app.Activity
    val pipSupported = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O
    fun enterPip() {
        if (pipSupported && pipActivity != null) {
            val params = PictureInPictureParams.Builder()
                .setAspectRatio(Rational(16, 9))
                .build()
            pipActivity.enterPictureInPictureMode(params)
        }
    }
    val all by viewModel.allItems.collectAsState()
    val streamState by viewModel.streamStatus.collectAsState()
    val streamMessage by viewModel.streamMessage.collectAsState()
    val playerSettings by viewModel.playerSettings.collectAsState()
    val playerPrefs = remember(context) { PlayerSettingsRepository(context) }
    val transient = itemOverride != null
    val torboxItem by viewModel.torboxPlaybackItem.collectAsState()
    val item = itemOverride ?: (if (itemId == 0) torboxItem else null) ?: remember(all, itemId) { all.firstOrNull { it.id == itemId } }

    if (item == null) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            Text("Loading…", color = Color.White, fontSize = 18.sp)
        }
        return
    }

    // TorBox cloud items are transient (id 0, never a Room row): keep their
    // position under torrent/file id and auto-advance to the next episode.
    val torboxRef = remember(item.url) { torboxRefFromUrl(item.url) }
    val isTorboxPlayback = torboxRef != null
    val torboxItems by viewModel.torboxItems.collectAsState()
    val torboxNext = remember(item.url, torboxItems) {
        if (isTorboxPlayback) nextTorboxEpisode(item.url, torboxItems) else null
    }
    // -1 until the saved position has been loaded (TorBox only).
    var torboxResumeMs by remember(item.url) {
        mutableLongStateOf(if (isTorboxPlayback) -1L else 0L)
    }
    var torboxAdvanced by remember(item.url) { mutableStateOf(false) }

    // Back (phone gesture or TV remote) must run the caller's exit hook so a
    // Play-now stream can delete its temporary copy on the host.

    // Library records played in the regular player route get the saved file
    // as source 0 plus /api/resolve addon streams as alternatives.
    val libraryRoute = itemOverride == null
    LaunchedEffect(item.id, libraryRoute) {
        if (libraryRoute) viewModel.loadLibrarySources(item)
    }
    DisposableEffect(item.id, libraryRoute) {
        onDispose {
            if (libraryRoute) viewModel.endLibraryPlayback()
        }
    }

    val nextEpisode = remember(all, item, transient) {
        if (transient) null else nextEpisodeAfter(all, item)
    }
    var showNext by remember(item.id) { mutableStateOf(false) }
    var hint by remember { mutableStateOf("") }
    var playbackError by remember(item.id) { mutableStateOf("") }
    var lastFallbackReason by remember(item.id) { mutableStateOf<String?>(null) }
    var retryBusy by remember(item.id) { mutableStateOf(false) }
    var lastRetryAtMs by remember(item.id) { mutableLongStateOf(0L) }
    var playbackRetryNonce by remember(item.id) { mutableIntStateOf(0) }
    var isBuffering by remember(item.id) { mutableStateOf(true) }
    var initialBuffering by remember(item.id) { mutableStateOf(true) }
    var bufferedAheadMs by remember(item.id) { mutableLongStateOf(0L) }
    var networkBps by remember(item.id) { mutableLongStateOf(0L) }
    var showStatsHud by remember(item.id) { mutableStateOf(false) }
    var statsSnapshot by remember(item.id) { mutableStateOf(PlaybackStatsSnapshot()) }
    var hudKeyPressedAtMs by remember(item.id) { mutableLongStateOf(0L) }
    // Bottom control bar: hidden by default; shown on any interaction, auto-hides
    // after 3s without interaction.
    var controlsVisible by remember(item.id) { mutableStateOf(false) }
    var controlsTick by remember(item.id) { mutableLongStateOf(0L) }
    var gestureLabel by remember { mutableStateOf("") }
    var gestureFraction by remember { mutableFloatStateOf(-1f) }

    // Surface a source-resolution failure (e.g. a dead magnet/fallback ran
    // out) once this player has seen a clean (blank) message state.
    var sawBlankMessage by remember(item.id) { mutableStateOf(streamMessage.isBlank()) }
    LaunchedEffect(streamMessage) {
        if (streamMessage.isBlank()) {
            sawBlankMessage = true
        } else if (sawBlankMessage) {
            playbackError = streamMessage
            isBuffering = false
        }
    }

    fun pokeControls() {
        controlsVisible = true
        controlsTick++
    }

    LaunchedEffect(controlsVisible, controlsTick, playerSettings.autoHideControlsSec) {
        if (controlsVisible && playerSettings.autoHideControlsSec > 0) {
            kotlinx.coroutines.delay(playerSettings.autoHideControlsSec * 1000L)
            controlsVisible = false
        }
    }

    fun showLevel(label: String, fraction: Float) {
        gestureLabel = label
        gestureFraction = fraction.coerceIn(0f, 1f)
    }

    // Keep the screen awake while the player is open; restore the
    // system brightness override when leaving.
    val activity = remember(context) {
        generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>().firstOrNull()
    }
    val audioManager = remember(context) {
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    DisposableEffect(activity) {
        val window = activity?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            val lp = window?.attributes
            if (lp != null && lp.screenBrightness >= 0f) {
                lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                window.attributes = lp
            }
        }
    }

    fun adjustVolume(steps: Int) {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val next = (cur + steps).coerceIn(0, max)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
        showLevel("Volume", next.toFloat() / max)
    }

    // ---- Player sessions ----
    val vlcTextureView = remember { TextureView(context) }
    var vlcSession by remember(item.id) { mutableStateOf<VlcPlaybackSession?>(null) }
    var exoSession by remember(item.id) { mutableStateOf<ExoPlayerSession?>(null) }
    val instanceToken = remember { Any() }
    var lastPositionMs by remember(item.id) { mutableLongStateOf(0L) }
    // Seek target for the next/current prepared source: initial resume point
    // (unless Restart) or the position captured before a source switch. A
    // seek before READY/Playing is deferred by the sessions.
    var pendingSeekMs by remember(item.id) {
        mutableLongStateOf(PlaybackStateUtils.clampResume(item.resumePositionMs, item.durationMs, startFromBeginning))
    }
    var healthyTicks by remember { mutableIntStateOf(0) }
    var exoStuckTicks by remember { mutableIntStateOf(0) }
    var autoRetryCount by remember { mutableIntStateOf(0) }
    var streamStalledSince by remember(item.id) { mutableLongStateOf(0L) }
    var audioOptions by remember(item.id) { mutableStateOf<List<String>>(emptyList()) }
    var subtitleOptions by remember(item.id) { mutableStateOf<List<String>>(emptyList()) }
    var selectedAudioIndex by remember(item.id) { mutableIntStateOf(-1) }
    var selectedSubtitleIndex by remember(item.id) { mutableIntStateOf(-1) }
    var pendingAudioTrackIndex by remember(item.id) { mutableIntStateOf(-1) }
    var pendingSubtitleTrackIndex by remember(item.id) { mutableIntStateOf(-1) }
    val streamSourceOptions by viewModel.streamSourceOptions.collectAsState()
    var showSources by remember(item.id) { mutableStateOf(false) }
    var showOptions by remember(item.id) { mutableStateOf(false) }
    var optionsInitialTab by remember(item.id) { mutableStateOf("Playback") }
    BackHandler { if (showOptions) showOptions = false else onExit() }
    var sleepDeadlineMs by remember(item.id) { mutableLongStateOf(0L) }
    var sleepAtEnd by remember(item.id) { mutableStateOf(false) }
    var showAudio by remember(item.id) { mutableStateOf(false) }
    // External players detected on this device (Kodi, VLC app, etc.)
    var externalPlayersAvailable by remember(item.id) { mutableStateOf(emptyList<ExternalVideoPlayer>()) }

    /** The session currently active (ExoPlayer preferred, else VLC). */
    val activeSession: com.flametv.player.PlayerController? = exoSession ?: vlcSession

    /** Human-readable label for the active player backend (shown prominently). */
    val playerBackend: String = when {
        exoSession != null -> "ExoPlayer"
        vlcSession != null -> "VLC"
        else -> "—"
    }
    val playerAccentColor = when {
        vlcSession != null -> Color(0xFF4CAF50)  // green for VLC
        exoSession != null -> YouTubeRed           // red (YouTube) for ExoPlayer
        else -> Color(0xFF2196F3)                 // blue for other
    }

    /** Announces "Player changed to VLC" etc. when the backend switches. */
    var lastBackend by remember(item.id) { mutableStateOf("") }
    var playerChangedHint by remember(item.id) { mutableStateOf("") }

    LaunchedEffect(playerBackend) {
        if (lastBackend.isNotBlank() && lastBackend != playerBackend) {
            playerChangedHint = "Player changed to $playerBackend"
        }
        lastBackend = playerBackend
    }

    LaunchedEffect(playerChangedHint) {
        if (playerChangedHint.isNotBlank()) {
            kotlinx.coroutines.delay(2_500)
            playerChangedHint = ""
        }
    }
    val currentPosition: () -> Long = { exoSession?.getCurrentPosition() ?: vlcSession?.getCurrentPosition() ?: 0L }
    val duration: () -> Long = { exoSession?.getDuration() ?: vlcSession?.getDuration() ?: 0L }
    val isPlaying: () -> Boolean = { exoSession?.isPlaying() == true || vlcSession?.isPlaying() == true }
    val togglePlay = {
        when {
            exoSession?.isPlaying() == true -> exoSession?.pause()
            vlcSession?.isPlaying() == true -> vlcSession?.pause()
            exoSession != null -> exoSession?.play()
            vlcSession != null -> vlcSession?.play()
        }
    }
    val seekTo = { ms: Long ->
        val target = PlaybackStateUtils.clampSeek(ms, duration())
        exoSession?.seekTo(target, false)
        vlcSession?.seekTo(target, false)
    }
    val releaseSessions = {
        vlcSession?.let {
            ActivePlayerRegistry.release(it, instanceToken)
            it.release()
        }
        vlcSession = null
        exoSession?.let {
            ActivePlayerRegistry.release(it, instanceToken)
            it.release()
        }
        exoSession = null
    }

    // Observe remote-control commands from the phone (sent via UDP).
    val remoteCtl by viewModel.remoteCtl.collectAsState()
    LaunchedEffect(remoteCtl) {
        val ctl = remoteCtl ?: return@LaunchedEffect
        when (ctl.op) {
            "play", "pause" -> togglePlay()
            "up" -> adjustVolume(1)
            "down" -> adjustVolume(-1)
            "volup" -> adjustVolume(1)
            "voldown" -> adjustVolume(-1)
            "left", "rewind", "seekback", "reverse" -> {
                val step = playerSettings.seekSeconds * 1000L
                seekTo((currentPosition() - step).coerceAtLeast(0))
            }
            "right", "forward", "seekfwd" -> {
                val step = playerSettings.seekSeconds * 1000L
                seekTo((currentPosition() + step).coerceAtMost(duration()))
            }
            "audio" -> {
                val session = exoSession ?: vlcSession
                val names = audioOptions
                val current = session?.getCurrentAudioTrackIndex() ?: -1
                // Force English audio first if available, then cycle only
                // through English tracks (or all tracks when there is no
                // English track). Works even while tracks are still loading.
                val englishIdx = names.indices.filter { isEnglishTrack(names[it]) }
                val choices = englishIdx.ifEmpty { names.indices.toList() }
                val engIdx = englishIdx.firstOrNull() ?: -1
                val next = when {
                    engIdx >= 0 && current != engIdx -> engIdx
                    choices.isNotEmpty() && current in choices ->
                        choices[(choices.indexOf(current) + 1) % choices.size]
                    choices.isNotEmpty() -> choices.first()
                    else -> 0
                }
                session?.setAudioTrack(next)
                hint = if (names.isNotEmpty()) names[next].take(32) else "Audio"
            }
            "ok" -> togglePlay()
            "seek" -> {
                val targetPos = ctl.ms.coerceAtLeast(0L)
                seekTo(targetPos)
            }
            "stop" -> {
                exoSession?.pause()
                vlcSession?.pause()
            }
        }
    }

    // Extra headers and explicit MIME for external / resolved streams.
    val streamPlayback by viewModel.streamPlayback.collectAsState()
    val activePlaybackSource by viewModel.activePlaybackSource.collectAsState()
    val activeSource = if (libraryRoute) activePlaybackSource else null

    // Stream URL: offline-first for the local library file on the phone,
    // otherwise the selected source URL (library alternative or server URL).
    val streamUrl = remember(
        item.url, item.fileName,
        streamPlayback?.url, streamPlayback?.fileName,
        activeSource?.url, activeSource?.fileName, activeSource?.kind
    ) {
        val rawUrl = if (libraryRoute) {
            activeSource?.url?.takeIf { it.isNotBlank() } ?: item.url
        } else {
            streamPlayback?.url?.takeIf { it.isNotBlank() } ?: item.url
        }
        val rawName = if (libraryRoute) {
            activeSource?.fileName?.takeIf { it.isNotBlank() } ?: item.fileName
        } else {
            streamPlayback?.fileName?.takeIf { it.isNotBlank() } ?: item.fileName
        }
        val allowLocal = activeSource == null ||
            activeSource.kind == StreamCandidate.Kind.LIBRARY
        if (allowLocal) {
            localLibraryFile(rawUrl, rawName)
                ?.let { Uri.fromFile(it).toString() } ?: rawUrl
        } else {
            rawUrl
        }
    }
    val streamHeaders = when {
        libraryRoute -> activeSource?.headers ?: emptyMap()
        else -> streamPlayback?.headers ?: emptyMap()
    }
    val streamMime = (if (libraryRoute) activeSource?.mime else streamPlayback?.mime)
        ?: TorrentFilenameParser.mimeTypeForFile(item.fileName.ifBlank { item.url })
    val streamSubtitles = when {
        libraryRoute -> activeSource?.subtitles?.takeIf { it.isNotEmpty() }
            ?: item.subtitleUrl?.takeIf { it.isNotBlank() }?.let {
                listOf(mapOf("url" to it, "label" to "Sidecar subtitle"))
            }
            ?: emptyList()
        else -> streamPlayback?.subtitles ?: emptyList()
    }

    /** One place for every source change: keep the playhead, detach the
     *  current player cleanly, select the candidate (lazy TorrServer
     *  resolution happens in the ViewModel), then the existing
     *  Exo -> VLC fallback path prepares the new URL and defers the seek
     *  until the player is ready. */
    val switchTo: (StreamCandidate) -> Unit = { candidate ->
        val alreadyCurrent =
            streamSourceOptions.firstOrNull { it.current }?.candidate == candidate
        if (!alreadyCurrent) {
            val pos = currentPosition().takeIf { it > 0L } ?: lastPositionMs
            lastPositionMs = pos
            if (item.id > 0 && pos > 0L) {
                viewModel.saveProgress(item.id, pos, duration())
            }
            pendingSeekMs = pos.coerceAtLeast(0L)
            // Carry over the user's audio/subtitle track choice to the new
            // source when the new player exposes a matching track.
            val activeExo = exoSession
            val activeVlc = vlcSession
            pendingAudioTrackIndex =
                activeExo?.getCurrentAudioTrackIndex()?.takeIf { it >= 0 }
                    ?: activeVlc?.getCurrentAudioTrackIndex()?.takeIf { it >= 0 }
                    ?: -1
            pendingSubtitleTrackIndex =
                activeExo?.getCurrentSubtitleTrackIndex()?.takeIf { it >= 0 }
                    ?: activeVlc?.getCurrentSubtitleTrackIndex()?.takeIf { it >= 0 }
                    ?: -1
            playbackError = ""
            retryBusy = false
            isBuffering = true
            streamStalledSince = 0L
            lastFallbackReason = null
            releaseSessions()
            viewModel.selectStreamCandidate(candidate)
        }
    }

    /** Auto-fallback: move to the next untried candidate (never loops).
     *  Returns false when every candidate has been tried. */
    val tryFallback: (String?) -> Boolean = { reason ->
        if (viewModel.hasRemainingStreamFallbacks()) {
            if (!reason.isNullOrBlank()) {
                lastFallbackReason = reason
                hint = "Switching to backup source…"
            }
            viewModel.advanceStreamCandidate()
            true
        } else {
            false
        }
    }

    // Load a saved TorBox position before the first prepare. The stream
    // effect below waits on torboxResumeMs and re-runs once loaded.
    LaunchedEffect(item.url) {
        if (isTorboxPlayback) {
            torboxResumeMs = runCatching { viewModel.getTorboxPosition(item.url) }
                .getOrDefault(0L)
            if (torboxResumeMs > 0L && !startFromBeginning) pendingSeekMs = torboxResumeMs
        } else {
            torboxResumeMs = 0L
        }
    }

    // Create/recreate session when streamUrl changes or first time.
    // Auto-select: try ExoPlayer first, fall back to VLC if Exo cannot prepare.
    LaunchedEffect(streamUrl, startFromBeginning, streamHeaders, streamMime, playbackRetryNonce, torboxResumeMs) {
        // TorBox: wait for the saved position before the first prepare.
        if (isTorboxPlayback && torboxResumeMs < 0L) return@LaunchedEffect
        playbackError = ""
        initialBuffering = true
        // Clear the stream cache if free storage is critically low (< 500 MB).
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            StreamTransport.maybeClearOnLowStorage(context)
        }
        // Release any previous session first
        releaseSessions()
        val resumeMs = pendingSeekMs
        if (resumeMs > 0L) lastPositionMs = resumeMs
        val carryAudio = pendingAudioTrackIndex
        val carrySubtitle = pendingSubtitleTrackIndex
        pendingAudioTrackIndex = -1
        pendingSubtitleTrackIndex = -1

        // Determine 10-bit / HDR10 content flag
        val tenBit = isTenBitContent(streamUrl, item.fileName)
        val subtitleTracks = if (streamSubtitles.isNotEmpty()) streamSubtitles else null

        var exoAttempt: ExoPlayerSession? = null
        var vlcAttempt: VlcPlaybackSession? = null
        var lastError: String? = null

        /** Try bundled LibVLC (software decode) on the same source after
         *  ExoPlayer fails with a decoder/codec error (e.g. HEVC/AV1 this
         *  phone cannot hardware-decode). Returns true if VLC took over. */
        fun tryVlcAfterExoError(resumeMs: Long, carryAudio: Int,
                                carrySubtitle: Int): Boolean {
            releaseSessions()
            try {
                val s = VlcPlaybackSession(context, vlcTextureView,
                    allowTenBitHw = tenBit)
                s.onPositionChanged = { currentMs, _ ->
                    lastPositionMs = currentMs
                    healthyTicks = if (currentMs > 0) healthyTicks + 1 else 0
                    if (healthyTicks >= 5) { healthyTicks = 0; autoRetryCount = 0; viewModel.saveWorkingSource(streamUrl) }
                }
                s.onStateChanged = { _ -> }
                s.onError = { errorMsg ->
                    if (vlcSession === s) {
                        if (!tryFallback(errorMsg)) {
                            lastFallbackReason = errorMsg
                            playbackError = errorMsg
                        }
                    }
                }
                var vlcAudioRestored = false
                var vlcSubtitleRestored = false
                s.onTracksChanged = { audioNames, subtitleNames ->
                    audioOptions = audioNames
                    subtitleOptions = subtitleNames
                    selectedAudioIndex = s.getCurrentAudioTrackIndex()
                    selectedSubtitleIndex = s.getCurrentSubtitleTrackIndex()
                    if (!vlcAudioRestored && audioNames.isNotEmpty()) {
                        if (carryAudio in audioNames.indices) {
                            vlcAudioRestored = true
                            s.setAudioTrack(carryAudio)
                        } else {
                            val prefIdx = forcedEnglishTrackIndex(
                                audioNames                            )
                            if (prefIdx >= 0) {
                                vlcAudioRestored = true
                                s.setAudioTrack(prefIdx)
                            }
                        }
                    }
                    if (!vlcSubtitleRestored && subtitleNames.isNotEmpty()) {
                        if (carrySubtitle in subtitleNames.indices) {
                            vlcSubtitleRestored = true
                            s.setSubtitleTrack(carrySubtitle)
                        } else {
                            val prefSubIdx = forcedEnglishTrackIndex(
                                subtitleNames                            )
                            if (prefSubIdx >= 0) {
                                vlcSubtitleRestored = true
                                s.setSubtitleTrack(prefSubIdx)
                            }
                        }
                    }
                }
                s.prepare(
                    streamUrl,
                    tenBit = tenBit,
                    headers = if (streamHeaders.isNotEmpty()) streamHeaders
                    else null,
                    subtitles = if (streamSubtitles.isNotEmpty())
                    streamSubtitles else null,
                    prebufferSec = playerSettings.prebufferSec,
                    noBuffer = playerSettings.noBuffer
                )
                if (resumeMs > 0L) s.seekTo(resumeMs, whenReady = true)
                s.play()
                initialBuffering = false
                vlcSession = s
                ActivePlayerRegistry.claim(s, instanceToken)
                return true
            } catch (e: Exception) {
                android.util.Log.e(
                    "PlayerScreen", "VLC fallback after Exo error failed", e)
                lastError = e.message ?: lastError
                return false
            }
        }

        // 1) Try ExoPlayer (Media3) first - hardware decode, best Range/seek
        try {
            val s = ExoPlayerSession(context, vlcTextureView)
            s.onBufferingChanged = { buffering -> isBuffering = buffering }
            s.onPositionChanged = { currentMs, _ ->
                lastPositionMs = currentMs
                healthyTicks = if (currentMs > 0) healthyTicks + 1 else 0
                if (healthyTicks >= 5) { healthyTicks = 0; autoRetryCount = 0 }
            }
            s.onStateChanged = { _ -> }
            s.onError = l@ { errorMsg ->
                // A player error means this source is dead: jump to the next
                // untried candidate. The session-identity guard ignores late
                // errors from a source that was already switched away from.
                // A decoder/hardware error (e.g. HEVC/AV1 this phone cannot
                // hardware-decode) may still play via VLC software decode on
                // the same source: try that before giving up on the source.
                if (exoAttempt === s || exoSession === s) {
                    val low = errorMsg.lowercase()
                    // Try VLC for ANY ExoPlayer failure, not just decoder errors.
                    // VLC handles more containers/codecs and may succeed where
                    // ExoPlayer fails (e.g. HBO streams with unusual DRM/codec).
                    if (vlcSession == null) {
                        if (tryVlcAfterExoError(resumeMs, carryAudio,
                            carrySubtitle)) {
                            return@l
                        }
                    }
                    if (!tryFallback(errorMsg)) {
                        lastFallbackReason = errorMsg
                        playbackError = errorMsg
                    }
                }
            }
            var exoAudioRestored = false
            var exoSubtitleRestored = false
            s.onTracksChanged = { audioNames, subtitleNames ->
                audioOptions = audioNames
                subtitleOptions = subtitleNames
                selectedAudioIndex = s.getCurrentAudioTrackIndex()
                selectedSubtitleIndex = s.getCurrentSubtitleTrackIndex()
                if (!exoAudioRestored && audioNames.isNotEmpty()) {
                    if (carryAudio in audioNames.indices) {
                        exoAudioRestored = true
                        s.setAudioTrack(carryAudio)
                    } else {
                        // Auto-select English audio if available
                        val prefIdx = forcedEnglishTrackIndex(
                            audioNames                        )
                        if (prefIdx >= 0) {
                            exoAudioRestored = true
                            s.setAudioTrack(prefIdx)
                        }
                    }
                }
                if (!exoSubtitleRestored && subtitleNames.isNotEmpty()) {
                    if (carrySubtitle in subtitleNames.indices) {
                        exoSubtitleRestored = true
                        s.setSubtitleTrack(carrySubtitle)
                    } else {
                        // Auto-select English subtitle if available
                        val prefSubIdx = forcedEnglishTrackIndex(
                            subtitleNames                        )
                        if (prefSubIdx >= 0) {
                            exoSubtitleRestored = true
                            s.setSubtitleTrack(prefSubIdx)
                        }
                    }
                }
            }
            s.prepare(
                streamUrl,
                if (streamHeaders.isNotEmpty()) streamHeaders else null,
                subtitles = subtitleTracks,
                mimeType = streamMime,
                prebufferSec = playerSettings.prebufferSec,
                noBuffer = playerSettings.noBuffer,
                noRebuffer = playerSettings.noRebuffer
            )
            if (resumeMs > 0L) s.seekTo(resumeMs, whenReady = true)
            // Single immutable 4s pre-buffer in StreamLoadControl; no runtime
            // threshold overrides or playWhenReady toggles.
            val prebuffered = s.prebufferThenPlay()
            if (prebuffered) {
                initialBuffering = false
                exoAttempt = s
            } else {
                lastError = s.consumePrebufferError() ?: "Could not buffer initial video"
                s.release()
            }
        } catch (e: Exception) {
            android.util.Log.e("PlayerScreen", "ExoPlayer cannot play this video", e)
            lastError = e.message
        }

        // 2) ExoPlayer failed to prepare -> try LibVLC (software/every-codec fallback)
        if (exoAttempt == null) {
            try {
                val s = VlcPlaybackSession(context, vlcTextureView, allowTenBitHw = tenBit)
                s.onPositionChanged = { currentMs, _ ->
                    lastPositionMs = currentMs
                    healthyTicks = if (currentMs > 0) healthyTicks + 1 else 0
                    if (healthyTicks >= 5) { healthyTicks = 0; autoRetryCount = 0 }
                }
                s.onStateChanged = { _ -> }
                s.onError = { errorMsg ->
                    if (vlcAttempt === s || vlcSession === s) {
                        if (!tryFallback(errorMsg)) {
                            lastFallbackReason = errorMsg
                            playbackError = errorMsg
                        }
                    }
                }
                var vlcAudioRestored = false
                var vlcSubtitleRestored = false
                s.onTracksChanged = { audioNames, subtitleNames ->
                    audioOptions = audioNames
                    subtitleOptions = subtitleNames
                    selectedAudioIndex = s.getCurrentAudioTrackIndex()
                    selectedSubtitleIndex = s.getCurrentSubtitleTrackIndex()
                    if (!vlcAudioRestored && audioNames.isNotEmpty()) {
                        if (carryAudio in audioNames.indices) {
                            vlcAudioRestored = true
                            s.setAudioTrack(carryAudio)
                        } else {
                            val prefIdx = forcedEnglishTrackIndex(
                                audioNames                            )
                            if (prefIdx >= 0) {
                                vlcAudioRestored = true
                                s.setAudioTrack(prefIdx)
                            }
                        }
                    }
                    if (!vlcSubtitleRestored && subtitleNames.isNotEmpty()) {
                        if (carrySubtitle in subtitleNames.indices) {
                            vlcSubtitleRestored = true
                            s.setSubtitleTrack(carrySubtitle)
                        } else {
                            val prefSubIdx = forcedEnglishTrackIndex(
                                subtitleNames                            )
                            if (prefSubIdx >= 0) {
                                vlcSubtitleRestored = true
                                s.setSubtitleTrack(prefSubIdx)
                            }
                        }
                    }
                }
                s.prepare(
                    streamUrl,
                    tenBit = tenBit,
                    headers = if (streamHeaders.isNotEmpty()) streamHeaders else null,
                    subtitles = subtitleTracks,
                    prebufferSec = playerSettings.prebufferSec,
                    noBuffer = playerSettings.noBuffer
                )
                if (resumeMs > 0L) s.seekTo(resumeMs, whenReady = true)
                s.play()
                initialBuffering = false
                vlcAttempt = s
            } catch (e: Exception) {
                android.util.Log.e("PlayerScreen", "LibVLC cannot play this video either", e)
                lastError = e.message ?: lastError
            }
        }

        // 3) Claim whichever player prepared successfully
        val exo = exoAttempt
        val vlc = vlcAttempt
        when {
            exo != null -> {
                ActivePlayerRegistry.claim(exo, instanceToken)
                exoSession = exo
                exoAttempt = null
            }
            vlc != null -> {
                ActivePlayerRegistry.claim(vlc, instanceToken)
                vlcSession = vlc
                vlcAttempt = null
            }
            else -> {
                val errorText = "No available player supports this video." +
                    (lastError?.let { ": $it" } ?: "") +
                    " Try converting it to H.264/AAC."
                if (!tryFallback(errorText)) playbackError = errorText
            }
        }
    }

    // Pause on background and release sessions when this screen is disposed.
    // Keyed on activity only: keying on exoSession/vlcSession ran onDispose
    // (releaseSessions) on every assignment, killing the player ~40ms after
    // prepare and leaving playback stuck on buffering.
    DisposableEffect(activity) {
        val lifecycle = (activity as? ComponentActivity)?.lifecycle
        val observer = object : LifecycleEventObserver {
            override fun onStateChanged(source: androidx.lifecycle.LifecycleOwner, event: Lifecycle.Event) {
                if (event == Lifecycle.Event.ON_STOP) {
                    // Release decoders, buffers and LAN/CDN sockets immediately
                    // when leaving the player instead of keeping them alive.
                    releaseSessions()
                }
            }
        }
        lifecycle?.addObserver(observer)
        onDispose {
            lifecycle?.removeObserver(observer)
            releaseSessions()
        }
    }

    // Host AI + ffprobe A/V sync estimate (non-blocking, auto-applied).
    LaunchedEffect(streamUrl, item.fileName) {
        if (streamUrl.isNotBlank()) viewModel.applyAiAvSync(item.fileName, streamUrl)
    }
    val avSyncStatus by viewModel.avSyncStatus.collectAsState()

    // Track buffered-ahead seconds for the read-ahead / pause-load status.
    LaunchedEffect(exoSession, vlcSession) {
        while (true) {
            kotlinx.coroutines.delay(500)
            bufferedAheadMs = activeSession?.bufferedAheadMs ?: 0L
            networkBps = activeSession?.networkBps ?: 0L
        }
    }

    // Optional diagnostics HUD: polled once a second only while visible.
    LaunchedEffect(showStatsHud, exoSession, vlcSession) {
        while (showStatsHud) {
            val exo = exoSession
            val active: com.flametv.player.PlayerController? = exo ?: vlcSession
            val dur = active?.getDuration() ?: 0L
            val ahead = active?.bufferedAheadMs ?: 0L
            val fmt = exo?.videoFormat
            statsSnapshot = PlaybackStatsSnapshot(
                bufferedAheadMs = ahead,
                bufferedPercent = if (dur > 0L) {
                    ((ahead.toFloat() / dur) * 100f).roundToInt().coerceIn(0, 100)
                } else 0,
                durationMs = dur,
                networkBps = active?.networkBps ?: 0L,
                videoBitrateBps = fmt?.bitrate?.toLong() ?: 0L,
                resolution = if (fmt != null && fmt.width > 0 && fmt.height > 0) {
                    "${fmt.width}×${fmt.height}"
                } else "—",
                codec = fmt?.codecs?.takeIf { it.isNotBlank() } ?: "—",
                cacheBytes = StreamTransport.cacheSpaceBytes(),
                droppedFrames = exo?.droppedVideoFrames ?: 0,
                cdnHost = exo?.activeCdnHost ?: "—",
                backend = active?.backendName ?: "—"
            )
            kotlinx.coroutines.delay(HUD_POLL_MS)
        }
    }

    // If a source keeps re-buffering after playback has started, move to the
    // next untried candidate instead of waiting forever on a slow link. The
    // initial pre-buffer is governed solely by prebufferThenPlay's no-growth
    // watchdog (no aggressive re-pause loops).
    var rebufferSince by remember { mutableStateOf(0L) }
    LaunchedEffect(isBuffering, exoSession, vlcSession, streamUrl) {
        rebufferSince = 0L
        while (true) {
            kotlinx.coroutines.delay(1_000)
            val active = activeSession
            if (active != null && isBuffering && isPlaying() && !initialBuffering) {
                if (rebufferSince == 0L) rebufferSince = System.currentTimeMillis()
                if (System.currentTimeMillis() - rebufferSince > 8_000L &&
                    viewModel.hasRemainingStreamFallbacks()
                ) {
                    rebufferSince = 0L
                    tryFallback("Buffering too long — trying next source")
                }
            } else {
                rebufferSince = 0L
            }
        }
    }

    // Watchdog: sample the playhead every 1s; ~4s of healthy playback resets
    // the auto-retry budget. If ExoPlayer is "playing" but making no progress
    // for ~4s (silent decode failure), release it and fall back to VLC.
    LaunchedEffect(exoSession) {
        while (true) {
            kotlinx.coroutines.delay(1_000)
            val active = activeSession
            // Source stalled at zero progress (dead torrent / unresponsive
            // URL): advance to the next untried candidate after the timeout.
            // While the initial pre-buffer is filling, use the longer timeout
            // so a slow-but-progressing cloud stream is not dropped.
            val waitingForPrebuffer = active != null &&
                (active.prebufferPhase == PrebufferPhase.WAITING || initialBuffering) && !isPlaying()
            val stallLimit = if (waitingForPrebuffer) PREBUFFER_STALL_TIMEOUT_MS else STALL_TIMEOUT_MS
            if (active != null &&
                viewModel.streamStatus.value == null &&
                viewModel.hasRemainingStreamFallbacks() &&
                currentPosition() <= 0L && !isPlaying()
            ) {
                if (active.bufferedAheadMs > 0L) {
                    // Bytes are arriving: keep resetting the stall timer.
                    streamStalledSince = System.currentTimeMillis()
                } else if (streamStalledSince == 0L) {
                    streamStalledSince = System.currentTimeMillis()
                } else if (System.currentTimeMillis() - streamStalledSince > stallLimit) {
                    streamStalledSince = 0L
                    tryFallback("Source stalled — trying next source")
                }
            } else {
                streamStalledSince = 0L
            }
            when (active) {
                is ExoPlayerSession -> {
                    val pos = active.getCurrentPosition()
                    // A cloud/remote file with AC3/EAC3/DTS audio on a TV
                    // without those hardware decoders makes ExoPlayer skip
                    // the audio track and play silently (no error). Hand the
                    // same source to LibVLC, which decodes those codecs in
                    // software, so the TV actually gets sound.
                    val noSupportedAudio = active.hasUnsupportedAudio
                    if (active.isPlaying() && pos > 0L && !noSupportedAudio) {
                        lastPositionMs = pos
                        exoStuckTicks = 0
                        if (++healthyTicks >= 4) {
                            healthyTicks = 0
                            autoRetryCount = 0
                        }
                    } else if (active.isPlaying() && (pos == 0L || noSupportedAudio)) {
                        if (noSupportedAudio && pos > 0L) lastPositionMs = pos
                        // Audio that ExoPlayer cannot decode is definitely
                        // silent, so switch sooner than a stalled playhead.
                        if (++exoStuckTicks >= if (noSupportedAudio) 2 else 4) {
                            val carryAudio = active.getCurrentAudioTrackIndex()
                            val carrySubtitle = active.getCurrentSubtitleTrackIndex()
                            exoSession?.let { ActivePlayerRegistry.release(it, instanceToken); it.release() }
                            exoSession = null
                            // Retry with VLC on the same source, preserving the
                            // current audio/subtitle track selection.
                            try {
                                val s = VlcPlaybackSession(context, vlcTextureView,
                                    allowTenBitHw = isTenBitContent(streamUrl, item.fileName))
                                s.onPositionChanged = { currentMs, _ ->
                                    lastPositionMs = currentMs
                                }
                                s.onError = { errorMsg ->
                                    if (vlcSession === s) {
                                        if (!tryFallback(errorMsg)) {
                            lastFallbackReason = errorMsg
                            playbackError = errorMsg
                        }
                                    }
                                }
                                var vlcAudioRestored = false
                                var vlcSubtitleRestored = false
                                s.onTracksChanged = { audioNames, subtitleNames ->
                                    audioOptions = audioNames
                                    subtitleOptions = subtitleNames
                                    selectedAudioIndex = s.getCurrentAudioTrackIndex()
                                    selectedSubtitleIndex = s.getCurrentSubtitleTrackIndex()
                                    if (!vlcAudioRestored && audioNames.isNotEmpty()) {
                                        if (carryAudio in audioNames.indices) {
                                            vlcAudioRestored = true
                                            s.setAudioTrack(carryAudio)
                                        } else {
                                            val prefIdx = forcedEnglishTrackIndex(
                                                audioNames                                            )
                                            if (prefIdx >= 0) {
                                                vlcAudioRestored = true
                                                s.setAudioTrack(prefIdx)
                                            }
                                        }
                                    }
                                    if (!vlcSubtitleRestored && subtitleNames.isNotEmpty()) {
                                        if (carrySubtitle in subtitleNames.indices) {
                                            vlcSubtitleRestored = true
                                            s.setSubtitleTrack(carrySubtitle)
                                        } else {
                                            val prefSubIdx = forcedEnglishTrackIndex(
                                                subtitleNames                                            )
                                            if (prefSubIdx >= 0) {
                                                vlcSubtitleRestored = true
                                                s.setSubtitleTrack(prefSubIdx)
                                            }
                                        }
                                    }
                                }
                                val pos = lastPositionMs
                                s.prepare(
                                    streamUrl,
                                    tenBit = isTenBitContent(streamUrl, item.fileName),
                                    headers = if (streamHeaders.isNotEmpty()) streamHeaders else null,
                                    subtitles = if (streamSubtitles.isNotEmpty()) streamSubtitles else null,
                                    prebufferSec = playerSettings.prebufferSec,
                                    audioDelayMs = playerSettings.audioDelayMs
                                )
                                if (pos > 0L) s.seekTo(pos, whenReady = true)
                                s.play()
                                vlcSession = s
                                ActivePlayerRegistry.claim(s, instanceToken)
                            } catch (e: Exception) {
                                val message = "ExoPlayer and VLC both failed: ${e.message}"
                                if (!tryFallback(message)) playbackError = message
                            }
                        }
                    } else {
                        exoStuckTicks = 0
                    }
                }
                is VlcPlaybackSession -> {
                    if (active.isPlaying() && active.getCurrentPosition() > 0L) {
                        lastPositionMs = active.getCurrentPosition()
                        if (++healthyTicks >= 5) {
                            healthyTicks = 0
                            autoRetryCount = 0
                        }
                    }
                }
            }
        }
    }

    // Auto-save progress every 10 seconds while playing.
    LaunchedEffect(exoSession) {
        while (true) {
            kotlinx.coroutines.delay(10_000)
            val active = activeSession
            if (active is ExoPlayerSession || active is VlcPlaybackSession) {
                if (isPlaying() && duration() > 0L) {
                    if (item.id > 0) viewModel.saveProgress(item.id, currentPosition(), duration())
                    else if (isTorboxPlayback) viewModel.saveTorboxPosition(
                        item.url, currentPosition(), duration()
                    )
                }
            }
        }
    }

    // Final TorBox position when leaving/pausing (the 10s loop covers playback).
    DisposableEffect(item.id) {
        onDispose {
            if (isTorboxPlayback) {
                val pos = lastPositionMs.takeIf { it > 0L } ?: currentPosition()
                val dur = duration()
                // Skip when the session is already gone (duration 0) so we
                // don't overwrite a cleared "finished" entry with a bare
                // position; the 10s autosave has the full duration.
                if (pos > 0L && dur > 0L) viewModel.saveTorboxPosition(item.url, pos, dur)
            }
        }
    }

    // Apply persisted playback speed, aspect ratio and volume boost to either backend.
    LaunchedEffect(exoSession, vlcSession, playerSettings.playbackSpeed, playerSettings.aspectRatio, playerSettings.volumeBoost) {
        val controller: PlayerController? = exoSession ?: vlcSession
        controller?.setPlaybackSpeed(playerSettings.playbackSpeed)
        controller?.setVolumeBoost(playerSettings.volumeBoost)
        exoSession?.aspectMode = playerSettings.aspectRatio
        vlcSession?.aspectMode = playerSettings.aspectRatio
    }

    // "End of episode" sleep timer: release when playback finishes.
    LaunchedEffect(sleepAtEnd) {
        if (!sleepAtEnd) return@LaunchedEffect
        while (sleepAtEnd) {
            kotlinx.coroutines.delay(2_000)
            val controller: PlayerController? = exoSession ?: vlcSession
            val dur = controller?.getDuration() ?: 0L
            if (dur > 0L && controller?.getCurrentPosition() ?: 0L >= dur - 1_000L) {
                if (item.id > 0) viewModel.saveProgress(item.id, dur, dur)
                releaseSessions()
                sleepAtEnd = false
                hint = "Sleep timer ended"
            }
        }
    }

    // Sleep timer: release all players at expiry.
    LaunchedEffect(sleepDeadlineMs) {
        if (sleepDeadlineMs <= 0L) return@LaunchedEffect
        while (sleepDeadlineMs > System.currentTimeMillis()) {
            kotlinx.coroutines.delay(1_000)
        }
        if (item.id > 0) viewModel.saveProgress(item.id, lastPositionMs, duration())
        releaseSessions()
        sleepDeadlineMs = 0L
        hint = "Sleep timer ended"
    }

    // Container focus for initial focus
    val containerFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { kotlinx.coroutines.delay(300); runCatching { containerFocus.requestFocus() } }
    val nextFocus = remember { FocusRequester() }
    val controlsFocus = remember { FocusRequester() }
    // When the control bar appears, move focus into it so D-pad can navigate.
    LaunchedEffect(controlsVisible) {
        if (controlsVisible) {
            kotlinx.coroutines.delay(50)
            runCatching { controlsFocus.requestFocus() }
        }
    }

    // Show the Up Next card as the closing credits start (last ~2 min),
    // or auto-advance TorBox episodes when autoplay-next is on (at the end).
    LaunchedEffect(exoSession, vlcSession, torboxNext, playerSettings.autoPlayNext) {
        while (true) {
            kotlinx.coroutines.delay(2_000)
            val controller: PlayerController? = exoSession ?: vlcSession
            val dur = controller?.getDuration() ?: 0L
            if (dur <= 0L) continue
            val remaining = dur - (controller?.getCurrentPosition() ?: 0L)
            if (isTorboxPlayback && torboxNext != null) {
                if (playerSettings.autoPlayNext) {
                    if (remaining <= 1_500L && !torboxAdvanced) {
                        torboxAdvanced = true
                        onPlayNextTorbox(torboxNext)
                        return@LaunchedEffect
                    }
                } else if (remaining in 0..CREDITS_WINDOW_MS) {
                    showNext = true
                }
            } else if (nextEpisode != null && !showNext && remaining in 0..CREDITS_WINDOW_MS) {
                showNext = true
            }
        }
    }

    // Key event handling for D-pad/remote navigation
    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .focusRequester(containerFocus)
            .focusable()
            // Touch: single tap shows controls; double-tap on the left
            // third rewinds 30s, right third forwards 30s, centre toggles play.
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { pokeControls() },
                    onDoubleTap = { offset ->
                        pokeControls()
                        val w = size.width
                        when {
                            w <= 0 -> togglePlay()
                            offset.x < w / 3f -> {
                                val step = playerSettings.seekSeconds * 1000L
                                seekTo((currentPosition() - step).coerceAtLeast(0))
                                hint = "-${playerSettings.seekSeconds}s"
                            }
                            offset.x > 2f * w / 3f -> {
                                val step = playerSettings.seekSeconds * 1000L
                                seekTo((currentPosition() + step).coerceAtMost(duration()))
                                hint = "+${playerSettings.seekSeconds}s"
                            }
                            else -> togglePlay()
                        }
                    }
                )
            }
            .onKeyEvent { event ->
                // Long-press INFO / MENU toggles the playback stats HUD.
                if (event.key == Key.Info || event.key == Key.Menu) {
                    if (event.type == KeyEventType.KeyDown) {
                        if (hudKeyPressedAtMs == 0L) hudKeyPressedAtMs = System.currentTimeMillis()
                    } else if (event.type == KeyEventType.KeyUp) {
                        if (hudKeyPressedAtMs > 0L &&
                            System.currentTimeMillis() - hudKeyPressedAtMs >= 600L
                        ) {
                            showStatsHud = !showStatsHud
                            pokeControls()
                        }
                        hudKeyPressedAtMs = 0L
                    }
                    return@onKeyEvent true
                }
                val wasVisible = controlsVisible
                if (event.type == KeyEventType.KeyDown && !wasVisible) pokeControls()
                if (playbackError.isNotBlank()) {
                    false
                } else if (event.key in setOf(Key.DirectionCenter, Key.Enter, Key.NumPadEnter)) {
                    // Center always toggles play/pause.
                    if (event.type == KeyEventType.KeyDown) togglePlay()
                    true
                } else if (wasVisible) {
                    // Controls visible: let D-pad navigate focus (return false).
                    // Volume keys still adjust volume.
                    when (event.key) {
                        Key.VolumeUp -> { if (event.type == KeyEventType.KeyDown) adjustVolume(1); true }
                        Key.VolumeDown -> { if (event.type == KeyEventType.KeyDown) adjustVolume(-1); true }
                        else -> false
                    }
                } else {
                    // Controls hidden: D-pad seeks / controls volume.
                    when (event.key) {
                        Key.DirectionLeft -> {
                            if (event.type == KeyEventType.KeyDown) {
                                val step = playerSettings.seekSeconds * 1000L
                                seekTo((currentPosition() - step).coerceAtLeast(0))
                                hint = "-${playerSettings.seekSeconds}s"
                            }
                            true
                        }
                        Key.DirectionRight -> {
                            if (event.type == KeyEventType.KeyDown) {
                                val step = playerSettings.seekSeconds * 1000L
                                seekTo((currentPosition() + step).coerceAtMost(duration()))
                                hint = "+${playerSettings.seekSeconds}s"
                            }
                            true
                        }
                        Key.DirectionUp -> { if (event.type == KeyEventType.KeyDown) adjustVolume(1); true }
                        Key.DirectionDown -> { if (event.type == KeyEventType.KeyDown) adjustVolume(-1); true }
                        Key.VolumeUp -> { if (event.type == KeyEventType.KeyDown) adjustVolume(1); true }
                        Key.VolumeDown -> { if (event.type == KeyEventType.KeyDown) adjustVolume(-1); true }
                        else -> false
                    }
                }
            }
    ) {
        // Video surface (shared by ExoPlayer and VLC).
        AndroidView(
            modifier = Modifier.fillMaxSize().align(Alignment.Center),
            factory = { ctx -> vlcTextureView }
        )

        // Buffering indicator (small, centre) for subsequent re-buffers.
        if (isBuffering && !initialBuffering && playbackError.isBlank() && !isPlaying()) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center).size(40.dp),
                color = playerAccentColor,
                strokeWidth = 3.dp
            )
        }

        // Audio track selector (top right) when multiple audio tracks exist.
        if (audioOptions.size > 1) {
            val currentAudioIdx = selectedAudioIndex
            val englishAudio = audioOptions.mapIndexed { idx, name -> idx to name }
                .filter { isEnglishTrack(it.second) }
            val audioChoices = englishAudio.ifEmpty {
                audioOptions.mapIndexed { idx, name -> idx to name }
            }
            Box(Modifier.align(Alignment.TopEnd).padding(16.dp)) {
                Button(
                    onClick = { showAudio = true },
                    shape = RoundedCornerShape(24.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF2A2A2A),
                        contentColor = Color.White
                    ),
                    modifier = Modifier.tvActivate { showAudio = true }
                ) {
                    Text("Audio ${audioOptions.size}", fontSize = 13.sp)
                }
                TvDropdownMenu(
                    expanded = showAudio,
                    onDismissRequest = { showAudio = false },
                    items = audioChoices.map { (idx, name) ->
                        TvDropdownItem(
                            label = if (idx == currentAudioIdx) "● $name" else name,
                            onClick = {
                                showAudio = false
                                (exoSession ?: vlcSession)?.setAudioTrack(idx)
                                selectedAudioIndex = idx
                            }
                        )
                    },
                    selectedIndex = audioChoices.indexOfFirst { it.first == currentAudioIdx },
                    modifier = Modifier.align(Alignment.TopEnd)
                        .padding(top = 44.dp, end = 16.dp)
                        .widthIn(max = 260.dp)
                )
            }
        }

        // Clean initial pre-buffer overlay: visible only during the first
        // STATE_BUFFERING phase, then removed once the 4s pre-buffer completes
        // so playback runs uninterrupted without further full-screen overlays.
        if (initialBuffering && isBuffering && playbackError.isBlank() && !isPlaying()) {
            Box(
                Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(52.dp),
                        color = playerAccentColor,
                        strokeWidth = 4.dp
                    )
                    Spacer(Modifier.height(14.dp))
                    Text(
                        "Preparing playback…",
                        color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold
                    )
                    val loadedSec = bufferedAheadMs / 1_000L
                    val rateTxt = if (networkBps > 0) {
                        " · ${String.format(Locale.US, "%.1f Mbps", networkBps / 1_000_000.0)}"
                    } else ""
                    Text(
                        "$loadedSec s buffered$rateTxt",
                        color = Color(0xFFCCCCCC), fontSize = 13.sp
                    )
                }
            }
        }

        // Centre play/pause overlay when paused and not buffering.
        if (!isPlaying() && !isBuffering && playbackError.isBlank() && !showOptions) {
            Box(Modifier.align(Alignment.Center)) {
                Button(
                    onClick = { togglePlay(); pokeControls() },
                    shape = RoundedCornerShape(50.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = playerAccentColor,
                        contentColor = Color.White
                    ),
                    modifier = Modifier.size(84.dp).tvActivate { togglePlay(); pokeControls() }
                ) {
                    Text("▶", fontSize = 34.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        // Stream-type label for transient (host-streamed) playback.
        if (transient && playbackError.isBlank()) {
            val chipLabel = streamState?.label?.takeIf { it.isNotBlank() }
                ?: if (streamState?.kind == "library") {
                    "Library file · saved on phone"
                } else {
                    "Magnet stream · temporary (auto-deletes)"
                }
            Box(
                Modifier.align(Alignment.TopStart).padding(16.dp)
                    .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(20.dp))
                .padding(horizontal = 12.dp, vertical = 6.dp)
            ) {
                Text(
                    "∞ $chipLabel",
                    color = Color.White, fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        // Seek / progress bar + time (YouTube-style bottom bar), shown when
        // controls are visible and no error.
        if (controlsVisible && playbackError.isBlank() && !showOptions) {
            val dur = duration()
            val pos = currentPosition()
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 40.dp)
                    .background(Color.Black.copy(alpha = 0.42f), RoundedCornerShape(16.dp))
                    .padding(horizontal = 32.dp, vertical = 12.dp)
            ) {
                // Time row: current | duration
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(timeText(pos), color = Color.White, fontSize = 12.sp)
                    Text(timeText(dur.coerceAtLeast(pos)), color = Color.White, fontSize = 12.sp)
                }
                Spacer(Modifier.height(8.dp))
                // Progress bar: buffered (dim) + played (YouTube red).
                Box(
                    Modifier.fillMaxWidth().height(6.dp)
                        .background(Color.White.copy(alpha = 0.25f), RoundedCornerShape(3.dp))
                ) {
                    if (dur > 0) {
                        val played = (pos.toFloat() / dur).coerceIn(0f, 1f)
                        Box(
                            Modifier.fillMaxWidth(played).height(6.dp)
                                .background(playerAccentColor, RoundedCornerShape(3.dp))
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
                // Play/pause button (prominent, YouTube red) plus the source
                // picker dropdown for internet streams with several candidates.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (streamSourceOptions.size > 1) {
                        Box {
                            Button(
                                onClick = { showSources = true },
                                shape = RoundedCornerShape(24.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Color(0xFF2A2A2A),
                                    contentColor = Color.White
                                ),
                                modifier = Modifier.tvActivate { showSources = true }
                                    .padding(end = 8.dp)
                            ) {
                                Text("Sources ${streamSourceOptions.size}", fontSize = 13.sp)
                            }
                            TvDropdownMenu(
                                expanded = showSources,
                                onDismissRequest = { showSources = false },
                                items = streamSourceOptions.map { opt ->
                                    TvDropdownItem(
                                        label = if (opt.current) "● ${opt.label}" else opt.label,
                                        badge = opt.badge,
                                        onClick = {
                                            showSources = false
                                            opt.candidate?.let { candidate ->
                                                switchTo(candidate)
                                            } ?: viewModel.selectStreamCandidate(opt.index)
                                        }
                                    )
                                },
                                selectedIndex = streamSourceOptions.indexOfFirst { it.current },
                                modifier = Modifier.align(Alignment.Center)
                                    .padding(top = 8.dp)
                                    .widthIn(max = 300.dp)
                            )
                        }
                    }
                    Button(
                        onClick = { togglePlay(); pokeControls() },
                        shape = RoundedCornerShape(24.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = playerAccentColor,
                            contentColor = Color.White
                        ),
                        modifier = Modifier.focusRequester(controlsFocus)
                            .tvActivate { togglePlay(); pokeControls() }
                    ) {
                        val isPlayingNow = isPlaying()
                        Text(
                            if (isPlayingNow) "⏸" else "▶",
                            fontSize = 24.sp, fontWeight = FontWeight.Bold
                        )
                    }
                    Button(
                        onClick = { optionsInitialTab = "Subtitles"; showOptions = true; pokeControls() },
                        shape = RoundedCornerShape(24.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF2A2A2A),
                            contentColor = Color.White
                        ),
                        modifier = Modifier.tvActivate { optionsInitialTab = "Subtitles"; showOptions = true; pokeControls() }
                            .padding(start = 8.dp)
                    ) { Text("CC Subtitles", fontSize = 13.sp) }
                    Button(
                        onClick = { showOptions = true; optionsInitialTab = "Playback"; pokeControls() },
                        shape = RoundedCornerShape(24.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF2A2A2A),
                            contentColor = Color.White
                        ),
                        modifier = Modifier.tvActivate { showOptions = true; optionsInitialTab = "Playback"; pokeControls() }
                            .padding(start = 8.dp)
                    ) { Text("⚙ Options", fontSize = 13.sp) }
                    Button(
                        onClick = { showStatsHud = !showStatsHud; pokeControls() },
                        shape = RoundedCornerShape(24.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF2A2A2A),
                            contentColor = Color.White
                        ),
                        modifier = Modifier.tvActivate { showStatsHud = !showStatsHud; pokeControls() }
                            .padding(start = 8.dp)
                    ) { Text(if (showStatsHud) "📊 Stats On" else "📊 Stats", fontSize = 13.sp) }
                }
            }
        }

        // Recoverable source-switch status.
        if (lastFallbackReason != null && playbackError.isBlank() && isBuffering) {
            PlaybackStatusBanner(
                text = "Switching to a backup source…",
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 72.dp).padding(horizontal = 20.dp)
            )
        }

        // Hint toast (e.g. ±10s, volume).
        if (hint.isNotBlank()) {
            Text(
                hint, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 28.dp)
                    .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(16.dp))
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            )
            LaunchedEffect(hint) {
                kotlinx.coroutines.delay(1_800); hint = ""
            }
        }

        // Gesture level overlay (volume).
        if (gestureFraction >= 0f) {
            Column(
                Modifier.align(Alignment.TopCenter).padding(top = 84.dp)
                    .background(Color.Black.copy(alpha = 0.65f), RoundedCornerShape(16.dp))
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    "$gestureLabel ${(gestureFraction * 100).roundToInt()}%",
                    color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold
                )
                Box(
                    Modifier.padding(top = 8.dp).width(160.dp).height(6.dp)
                        .background(Color.White.copy(alpha = 0.3f), RoundedCornerShape(3.dp))
                ) {
                    Box(
                        Modifier.fillMaxSize().fillMaxWidth(gestureFraction)
                            .background(Color.White, RoundedCornerShape(3.dp))
                    )
                }
            }
            LaunchedEffect(gestureLabel, gestureFraction) {
                kotlinx.coroutines.delay(1_500); gestureFraction = -1f
            }
        }

        // Error overlay (centre) with plain-language mapping and actions.
        if (playbackError.isNotBlank()) {
            LaunchedEffect(playbackError) { runCatching { retryFocus.requestFocus() } }
            val backendLabel = when {
                vlcSession != null -> "VLC"
                exoSession != null -> "ExoPlayer"
                else -> "Player"
            }
            val errorState = PlaybackErrorMapper.map(
                raw = playbackError,
                backend = backendLabel,
                activeUrl = streamUrl,
                sourceCount = streamSourceOptions.size.coerceAtLeast(1),
                triedCount = 0,
                lastFallbackReason = lastFallbackReason
            )
            Box(Modifier.align(Alignment.Center).padding(24.dp)) {
                PlaybackErrorOverlay(
                    state = errorState,
                    busy = retryBusy,
                    primaryFocus = retryFocus,
                    onRetry = {
                        val now = System.currentTimeMillis()
                        if (!retryBusy && !PlaybackStateUtils.shouldDebounce(now, lastRetryAtMs)) {
                            lastRetryAtMs = now
                            retryBusy = true
                            playbackError = ""
                            autoRetryCount = 0
                            pendingSeekMs = lastPositionMs
                            playbackRetryNonce++
                            retryBusy = false
                        }
                    },
                    onNextSource = {
                        if (viewModel.hasRemainingStreamFallbacks()) {
                            lastFallbackReason = playbackError
                            pendingSeekMs = 0L  // start over on new source
                            viewModel.advanceStreamCandidate()
                        } else {
                            hint = "No other source available."
                        }
                    },
                    onSwitchBackend = {
                        // Recreate on same URL; LaunchedEffect will try Exo then VLC.
                        playbackError = ""
                        autoRetryCount = 0
                        pendingSeekMs = lastPositionMs
                        hint = "Switching player…"
                        playbackRetryNonce++
                    },
                    onOpenSources = {
                        showSources = streamSourceOptions.size > 1
                        controlsVisible = true
                        if (streamSourceOptions.size <= 1) {
                            hint = "No other sources available for this title."
                        }
                    },
                    onBack = {
                        playbackError = ""
                        releaseSessions()
                        onExit()
                    }
                )
            }
            if (externalPlayersAvailable.isNotEmpty()) {
                Column(Modifier.align(Alignment.BottomCenter).padding(bottom = 96.dp)) {
                    Text("Or open in:", color = Color(0xFFB3B3B3), fontSize = 13.sp)
                    externalPlayersAvailable.forEach { player ->
                        Button(
                            onClick = {
                                playbackError = ""
                                ExternalPlayerDetector.openInBestInstalledPlayer(context, streamUrl)
                            },
                            shape = RoundedCornerShape(8),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF3F51B5), contentColor = Color.White
                            ),
                            modifier = Modifier.tvActivate {
                                playbackError = ""
                                ExternalPlayerDetector.openInBestInstalledPlayer(context, streamUrl)
                            }
                        ) { Text("📱  ${player.displayName}", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                    }
                }
            }
        }

        // Up Next card.
        if (showNext && nextEpisode != null) {
            Column(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 72.dp)
                    .background(Color.Black.copy(alpha = 0.8f), RoundedCornerShape(12.dp))
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    "Up Next: ${nextEpisode.episodeTitle.ifBlank { nextEpisode.title }}",
                    color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold
                )
                Button(
                    onClick = {
                        viewModel.saveProgress(item.id, lastPositionMs, vlcSession?.getDuration() ?: 0)
                        onPlayNext(nextEpisode.id)
                    },
                    shape = RoundedCornerShape(8),
                    colors = ButtonDefaults.buttonColors(containerColor = YouTubeRedDim, contentColor = Color.White),
                    modifier = Modifier.focusRequester(nextFocus).padding(top = 14.dp)
                        .tvActivate {
                            viewModel.saveProgress(item.id, lastPositionMs, vlcSession?.getDuration() ?: 0)
                            onPlayNext(nextEpisode.id)
                        }
                ) { Text("▶  Next Episode", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                Text("Press Back to return to details", color = Color(0xFFB3B3B3), fontSize = 13.sp,
                    modifier = Modifier.padding(top = 10.dp))
            }
        }

        // TorBox Up Next (manual when autoplay-next is off).
        val nextTb = torboxNext
        if (showNext && isTorboxPlayback && nextTb != null && !playerSettings.autoPlayNext) {
            Column(
                Modifier.align(Alignment.BottomCenter).padding(bottom = 72.dp)
                    .background(Color.Black.copy(alpha = 0.8f), RoundedCornerShape(12.dp))
                    .padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    "Up Next: ${nextTb.displayTitle.ifBlank { nextTb.name }}",
                    color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold
                )
                Button(
                    onClick = { onPlayNextTorbox(nextTb) },
                    shape = RoundedCornerShape(8),
                    colors = ButtonDefaults.buttonColors(containerColor = YouTubeRedDim, contentColor = Color.White),
                    modifier = Modifier.focusRequester(nextFocus).padding(top = 14.dp)
                        .tvActivate { onPlayNextTorbox(nextTb) }
                ) { Text("▶  Next Episode", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                Text("Press Back to return to details", color = Color(0xFFB3B3B3), fontSize = 13.sp,
                    modifier = Modifier.padding(top = 10.dp))
            }
        }
        // Buffering / paused-loading status so a brief fill never looks frozen.
        if (playbackError.isBlank() && !isPlaying() &&
            (isBuffering || bufferedAheadMs > 0L)
        ) {
            val targetSec = StreamLoadControl.BUFFER_FOR_PLAYBACK_MS / 1_000L
            val loadedSec = bufferedAheadMs / 1_000L
            val rate = if (networkBps > 0) {
                val mbps = networkBps / 1_000_000.0
                String.format(java.util.Locale.US, "%.1f Mbps", mbps)
            } else ""
            val rateTxt = if (rate.isNotEmpty()) " · $rate" else ""
            val prebuffering = (exoSession?.prebufferPhase == PrebufferPhase.WAITING) ||
                (activeSession?.prebufferPhase == PrebufferPhase.WAITING)
            val status = if (prebuffering) {
                "Pre-buffering… (${minOf(loadedSec, targetSec)}/${targetSec}s cached$rateTxt)"
            } else if (isBuffering) {
                "Buffering ahead… (${minOf(loadedSec, targetSec)}/${targetSec}s cached$rateTxt)"
            } else {
                "Paused · ${loadedSec}s buffered$rateTxt"
            }
            PlaybackStatusBanner(
                text = status,
                modifier = Modifier.align(Alignment.TopCenter)
                    .padding(top = 72.dp).padding(horizontal = 20.dp)
            )
        }

        // Focus-neutral diagnostic HUD (only composed while toggled on).
        if (showStatsHud) {
            PlaybackStatsHud(
                snapshot = statsSnapshot,
                onClearCache = {
                    viewModel.viewModelScope.launch {
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            StreamTransport.clearCache(context)
                        }
                        statsSnapshot = statsSnapshot.copy(cacheBytes = 0L)
                        hint = "Stream cache cleared"
                    }
                },
                modifier = Modifier.align(Alignment.TopStart).padding(12.dp)
            )
        }

        if (avSyncStatus.isNotBlank() && playbackError.isBlank()) {
            PlaybackStatusBanner(
                text = avSyncStatus,
                modifier = Modifier.align(Alignment.TopCenter)
                    .padding(top = 120.dp).padding(horizontal = 20.dp)
            )
        }

        // Plain-language resolution/buffering state (non-blocking).
        if (playbackError.isBlank() && isBuffering && !streamState?.detail.isNullOrBlank()) {
            PlaybackStatusBanner(
                text = streamState?.detail.orEmpty(),
                modifier = Modifier.align(Alignment.TopCenter)
                    .padding(top = 72.dp).padding(horizontal = 20.dp)
            )
        }

        // Recoverable source-switch / buffering notice (non-blocking).
        if (lastFallbackReason != null && playbackError.isBlank() && isBuffering) {
            PlaybackStatusBanner(
                text = "Switching to a backup source…",
                modifier = Modifier.align(Alignment.TopCenter)
                    .padding(top = 72.dp).padding(horizontal = 20.dp),
                onCancel = {
                    lastFallbackReason = null
                    isBuffering = false
                    hint = "Canceled backup switch"
                }
            )
        }

        // Player Options sheet (touch + D-pad).
        if (showOptions) {
            val backendLabel = when {
                vlcSession != null -> "VLC"
                exoSession != null -> "ExoPlayer"
                else -> "Auto"
            }
            PlayerOptionsSheet(
                settings = playerSettings,
                backendLabel = backendLabel,
                currentSpeed = playerSettings.playbackSpeed,
                audioNames = audioOptions,
                currentAudioIndex = selectedAudioIndex,
                subtitleNames = subtitleOptions,
                currentSubtitleIndex = selectedSubtitleIndex,
                onUpdate = { updated ->
                    viewModel.viewModelScope.launch { playerPrefs.update { updated } }
                },
                onSpeedChange = { sp ->
                    exoSession?.setPlaybackSpeed(sp)
                    vlcSession?.setPlaybackSpeed(sp)
                },
                onAudioTrack = { idx ->
                    (exoSession ?: vlcSession)?.setAudioTrack(idx)
                    selectedAudioIndex = idx
                },
                onSubtitleTrack = { idx ->
                    (exoSession ?: vlcSession)?.setSubtitleTrack(idx)
                    selectedSubtitleIndex = idx
                },
                onAspectRatio = { mode ->
                    exoSession?.aspectMode = mode
                    vlcSession?.aspectMode = mode
                },
                onStartOver = {
                    pendingSeekMs = 0L
                    if (item.id > 0) viewModel.saveProgress(item.id, 0L, 0L)
                    seekTo(0L)
                    togglePlay()
                },
                onSleepTimer = { min ->
                    sleepDeadlineMs = if (min > 0) System.currentTimeMillis() + min * 60_000L else 0L
                    sleepAtEnd = min == -1
                },
                onClose = { showOptions = false; optionsInitialTab = "Playback"; pokeControls() },
                initialTab = optionsInitialTab
            )
        }

    }
}

/** One-second sample of playback/transport health for the diagnostics HUD. */
private data class PlaybackStatsSnapshot(
    val bufferedAheadMs: Long = 0L,
    val bufferedPercent: Int = 0,
    val durationMs: Long = 0L,
    val networkBps: Long = 0L,
    val videoBitrateBps: Long = 0L,
    val resolution: String = "—",
    val codec: String = "—",
    val cacheBytes: Long = 0L,
    val droppedFrames: Int = 0,
    val cdnHost: String = "—",
    val backend: String = "—"
)

private fun formatMbps(bps: Long): String =
    if (bps > 0L) String.format(Locale.US, "%.1f Mbps", bps / 1_000_000.0) else "—"

/**
 * Toggleable playback diagnostics overlay for TV debugging. Focus-neutral
 * (no focusable/composable targets except the optional clear-cache button)
 * and composed only while visible, so it cannot steal D-pad focus from the
 * player during normal playback.
 */
@Composable
private fun PlaybackStatsHud(
    snapshot: PlaybackStatsSnapshot,
    onClearCache: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cacheMb = snapshot.cacheBytes / (1024L * 1024L)
    val maxCacheMb = StreamTransport.CACHE_MAX_BYTES / (1024L * 1024L)
    Column(
        modifier = modifier
            .background(Color.Black.copy(alpha = 0.78f), RoundedCornerShape(10.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Text(
            "Stats · ${snapshot.backend} · ${snapshot.cdnHost}",
            color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold
        )
        Text(
            "Buffer: ${snapshot.bufferedAheadMs / 1_000}s ahead (${snapshot.bufferedPercent}% of ${timeText(snapshot.durationMs)})",
            color = Color(0xFFE0E0E0), fontSize = 12.sp
        )
        Text(
            "Net ${formatMbps(snapshot.networkBps)} · Video ${formatMbps(snapshot.videoBitrateBps)}",
            color = Color(0xFFE0E0E0), fontSize = 12.sp
        )
        Text(
            "${snapshot.resolution} ${snapshot.codec} · Dropped ${snapshot.droppedFrames}",
            color = Color(0xFFE0E0E0), fontSize = 12.sp
        )
        Text(
            "Cache: $cacheMb / $maxCacheMb MB",
            color = Color(0xFFE0E0E0), fontSize = 12.sp
        )
        Button(
            onClick = onClearCache,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Color(0xFF333333), contentColor = Color.White
            ),
            modifier = Modifier.tvActivate { onClearCache() }
        ) { Text("Clear cache", fontSize = 11.sp) }
    }
}
