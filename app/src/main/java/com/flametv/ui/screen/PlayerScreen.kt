package com.flametv.ui.screen

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.media.AudioManager
import android.view.WindowManager
import java.util.Locale
import java.net.URLDecoder
import android.net.Uri
import android.view.TextureView
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flametv.data.database.MediaItemEntity
import com.flametv.server.DirectLink
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.nextEpisodeAfter
import com.flametv.ui.tvActivate
import java.io.File
import kotlin.math.roundToInt
import com.flametv.player.ExoPlayerSession
import com.flametv.ui.screen.VlcPlaybackSession
import com.flametv.ui.theme.TextSecondary

/**
 * Opening credits/recap skip for TV episodes when the "Auto-skip opening
 * credits/recaps" setting is on. Only applies when playback starts near
 * the top of the episode (resume point below the guard) - never when
 * resuming mid-episode. Seeks to at least [INTRO_MIN_SKIP_MS].
 */
private const val INTRO_RESUME_GUARD_MS = 120_000L
private const val INTRO_MIN_SKIP_MS = 90_000L

/** Show the Up Next card this close to the end (closing credits). */
private const val CREDITS_WINDOW_MS = 120_000L

/**
 * Single-active-player registry: only one VLC player may stream at a
 * time across the whole app. Claiming a slot releases the previous
 * player first, so opening a new title (or an Up Next episode) closes
 * the old stream — LAN sockets and player slots included —
 * instead of letting two instances overlap.
 */
private object ActiveVlcPlayerRegistry {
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

/** Detects 10-bit / HDR10 video content from a filename or URL.
 *
 * Looks for explicit "10bit"/"10-bit" tokens, HEVC/x265/H.265 at 2160p/4K
 * (commonly 10-bit), AV1, and HDR10/Dolby Vision markers. Returns true when
 * the content should use LibVLC's 10-bit hardware decoding path.
 */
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

/** One selectable audio track in the language dropdown. */
private data class AudioTrackOption(
    val index: Int,
    val label: String,
    val language: String,
    val selected: Boolean
)

/**"English (2)" style label for a track with an ISO language tag. */
private fun audioTrackLabel(language: String?, displayNumber: Int): String {
    val name = language?.takeIf { it.isNotBlank() }?.let { tag ->
        runCatching { Locale.forLanguageTag(tag).getDisplayLanguage(Locale.ENGLISH) }
            .getOrNull()?.takeIf { it.isNotBlank() && it != tag } ?: tag
    }
    return if (name.isNullOrBlank()) "Track $displayNumber" else "$name ($displayNumber)"
}

/**
 * Full-screen VLC/LibVLC streaming from the LAN HTTP/WebDAV URL or local file.
 * HTTP Range requests give instant seeking; video bytes are never cached on the Onn box.
 *
 * D-pad: Left/Right = seek -/+10s, Up = audio-language dropdown, Down = cycle subtitles/off,
 *        Center (via on-screen controller) = play/pause, VolumeUp/Down = volume.
 * Touch: swipe up/down on the left half = brightness, on the right half = volume.
 * The screen is kept awake (FLAG_KEEP_SCREEN_ON) while this screen is open.
 */
@Composable
fun PlayerScreen(
    viewModel: LibraryViewModel,
    itemId: Int,
    onExit: () -> Unit,
    onPlayNext: (Int) -> Unit,
    /** True = ignore saved position and start at 0 (Details "Restart"). */
    startFromBeginning: Boolean = false,
    /** Play-now stream: an in-memory item that is never stored in Room. */
    itemOverride: MediaItemEntity? = null
) {
    val context = LocalContext.current
    val all by viewModel.allItems.collectAsState()
    val settings by viewModel.settings.collectAsState()
    val streamState by viewModel.streamStatus.collectAsState()
    val transient = itemOverride != null
    val item = itemOverride ?: remember(all, itemId) { all.firstOrNull { it.id == itemId } }

    if (item == null) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            Text("Loading…", color = Color.White, fontSize = 18.sp)
        }
        return
    }

    // Back (phone gesture or TV remote) must run the caller's exit hook so a
    // Play-now stream can delete its temporary copy on the host.
    BackHandler { onExit() }

    val nextEpisode = remember(all, item, transient) {
        if (transient) null else nextEpisodeAfter(all, item)
    }
    var showNext by remember(item.id) { mutableStateOf(false) }
    var hint by remember { mutableStateOf("") }
    // Last known playback position and auto-retry bookkeeping.
    var lastPositionMs by remember(item.id) { mutableLongStateOf(0L) }
    var healthyTicks by remember { mutableIntStateOf(0) }
    // Watchdog: if ExoPlayer is playing but position stays at 0 for
    // too long (silent decode failure, e.g. HEVC Main 10 without decoder),
    // release it and fall back to VLC after ~10s of no progress.
    var exoStuckTicks by remember { mutableIntStateOf(0) }
    var autoRetryCount by remember { mutableIntStateOf(0) }
    // User-selected player preference: "auto" tries ExoPlayer first then VLC,
    // "exo" forces ExoPlayer only, "vlc" forces VLC only.
    var playerChoice by remember(item.id) { mutableStateOf("auto") }
    // Last error shown in the error panel.
    var playbackError by remember(item.id) { mutableStateOf("") }
    var isBuffering by remember(item.id) { mutableStateOf(true) }
    // External players detected on this device (Kodi, VLC app, etc.)
    var externalPlayersAvailable by remember(item.id) { mutableStateOf(emptyList<ExternalVideoPlayer>()) }
    // Whether the audio language dropdown is open.
    var showAudioMenu by remember { mutableStateOf(false) }
    // Whether the player-choice dropdown is open.
    var showPlayerMenu by remember { mutableStateOf(false) }
    // Bottom control bar: hidden by default; a touch-down anywhere or any
    // D-pad/key press (pokeControls) shows it, then it auto-hides after
    // 3s without another interaction.
    var controlsVisible by remember(item.id) { mutableStateOf(false) }
    var controlsTick by remember(item.id) { mutableLongStateOf(0L) }

    fun pokeControls() {
        controlsVisible = true
        controlsTick++
    }

    LaunchedEffect(controlsVisible, controlsTick) {
        if (controlsVisible) {
            kotlinx.coroutines.delay(3_000)
            controlsVisible = false
        }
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
    var gestureLabel by remember { mutableStateOf("") }
    var gestureFraction by remember { mutableFloatStateOf(-1f) }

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

    fun showLevel(label: String, fraction: Float) {
        gestureLabel = label
        gestureFraction = fraction.coerceIn(0f, 1f)
    }

    fun adjustVolume(steps: Int) {
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        val next = (cur + steps).coerceIn(0, max)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
        showLevel("Volume", next.toFloat() / max)
    }

    // ---- VLC Playback Session ----
    val vlcTextureView = remember { TextureView(context) }
    var vlcSession by remember(item.id) { mutableStateOf<VlcPlaybackSession?>(null) }
    var exoSession by remember(item.id) { mutableStateOf<ExoPlayerSession?>(null) }
    val instanceToken = remember { Any() }
    var audioOptions by remember(item.id) { mutableStateOf<List<AudioTrackOption>>(emptyList()) }

    // Observe remote-control commands from the phone (sent via UDP).
    // collectAsState() starts/stops collection with the composition lifecycle;
    // LaunchedEffect reacts to each new value.
    val remoteCtl by viewModel.remoteCtl.collectAsState()
    LaunchedEffect(remoteCtl) {
        val ctl = remoteCtl ?: return@LaunchedEffect
        when (ctl.op) {
            "play", "pause" -> {
                if (exoSession?.isPlaying() == true) {
                    exoSession?.pause()
                } else if (vlcSession?.isPlaying() == true) {
                    vlcSession?.pause()
                } else if (exoSession != null) {
                    exoSession?.play()
                } else if (vlcSession != null) {
                    vlcSession?.play()
                } else {
                    /* no session to toggle */
                }
            }
            "seek" -> {
                val currentPos = exoSession?.getCurrentPosition()
                    ?: vlcSession?.getCurrentPosition() ?: 0L
                val targetPos = ctl.ms.coerceAtLeast(0L)
                exoSession?.seekTo(targetPos)
                vlcSession?.seekTo(targetPos)
            }
            "stop" -> {
                exoSession?.pause()
                vlcSession?.pause()
            }
        }
    }

    // Stream URL: offline-first on the phone, falls back to server URL on TVs.
    val streamUrl = remember(item.url, item.fileName) {
        localLibraryFile(item.url, item.fileName)
            ?.let { Uri.fromFile(it).toString() } ?: item.url
    }

    // Extra headers for external https:// streams resolved via /api/resolve
    // (Referer, User-Agent, Authorization, Cookie).
    val streamPlayback by viewModel.streamPlayback.collectAsState()
    val streamHeaders = streamPlayback?.headers ?: emptyMap<String, String>()

    // Create/recreate session when streamUrl changes or first time
    LaunchedEffect(streamUrl, startFromBeginning, playerChoice) {
        // Release any previous session first
        vlcSession?.let {
            ActiveVlcPlayerRegistry.release(it, instanceToken)
            it.release()
        }
        vlcSession = null
        exoSession?.let {
            ActiveVlcPlayerRegistry.release(it, instanceToken)
            it.release()
        }
        exoSession = null

        // Determine 10-bit / HDR10 content flag
        val tenBit = isTenBitContent(streamUrl, item.fileName)

        var exoAttempt: ExoPlayerSession? = null
        var vlcAttempt: VlcPlaybackSession? = null
        var lastError: String? = null

        // 1) Try ExoPlayer (Media3) first - hardware decode, best Range/seek
        //    Runs for "auto" or "exo"; skipped for "vlc" or "ext".
        if (playerChoice == "auto" || playerChoice == "exo") {
            try {
                val s = ExoPlayerSession(context, vlcTextureView)
                s.onBufferingChanged = { buffering -> isBuffering = buffering }
                s.onPositionChanged = { currentMs, _ ->
                    lastPositionMs = currentMs
                    healthyTicks = if (currentMs > 0) healthyTicks + 1 else 0
                    if (healthyTicks >= 5) { healthyTicks = 0; autoRetryCount = 0 }
                }
                s.onStateChanged = { _ -> }
                s.onError = { errorMsg -> playbackError = errorMsg }
                s.onTracksChanged = { audioNames, _ ->
                    audioOptions = audioNames.mapIndexed { idx, name ->
                        AudioTrackOption(index = idx, label = name, language = name, selected = false)
                    }
                }
                s.prepare(streamUrl, if (streamHeaders.isNotEmpty()) streamHeaders else null)
                s.play()
                exoAttempt = s
            } catch (e: Exception) {
                android.util.Log.e("PlayerScreen", "ExoPlayer cannot play this video", e)
                lastError = e.message
            }
        }

        // 2) ExoPlayer failed to prepare -> try LibVLC (software/every-codec fallback)
        //    Runs for "auto" or "vlc"; skipped for "exo" or "ext".
        if (exoAttempt == null && (playerChoice == "auto" || playerChoice == "vlc")) {
            try {
                val s = VlcPlaybackSession(context, vlcTextureView, allowTenBitHw = tenBit)
                s.onPositionChanged = { currentMs, _ ->
                    lastPositionMs = currentMs
                    healthyTicks = if (currentMs > 0) healthyTicks + 1 else 0
                    if (healthyTicks >= 5) { healthyTicks = 0; autoRetryCount = 0 }
                }
                s.onStateChanged = { _ -> }
                s.onError = { errorMsg -> playbackError = errorMsg }
                s.onTracksChanged = { audioNames, _ ->
                    audioOptions = audioNames.mapIndexed { idx, name ->
                        AudioTrackOption(index = idx, label = name, language = name, selected = false)
                    }
                }
                s.prepare(streamUrl, tenBit = tenBit)
                s.play()
                vlcAttempt = s
            } catch (e: Exception) {
                android.util.Log.e("PlayerScreen", "LibVLC cannot play this video either", e)
                lastError = e.message ?: lastError
            }
        }

        // 3) No player could prepare the video -> check for external players
        when {
            exoAttempt != null -> {
                ActiveVlcPlayerRegistry.claim(exoAttempt, instanceToken)
                exoSession = exoAttempt
            }
            vlcAttempt != null -> {
                ActiveVlcPlayerRegistry.claim(vlcAttempt, instanceToken)
                vlcSession = vlcAttempt
            }
            else -> {
                // Check if any external player (Kodi, VLC) is installed
                val externalPlayers = ExternalPlayerDetector.availablePlayers(context)
                if (externalPlayers.isNotEmpty()) {
                    val names = externalPlayers.joinToString(" / ") { it.displayName }
                    playbackError = "No built-in player supports this video (" +
                        (lastError ?: "unknown error") + "). " +
                        "External player found: $names — tap an external player button to open."
                    externalPlayersAvailable = externalPlayers
                } else {
                    playbackError = "No available player supports this video. " +
                        "ExoPlayer and VLC both failed" +
                        (lastError?.let { ": $it" } ?: ".") +
                        " Try converting it to H.264/AAC or opening it in an external player."
                    externalPlayersAvailable = emptyList()
                }
            }
        }
    }

    // Release the captured ExoPlayer/VLC sessions when this effect is
    // disposed (backing out of the player, Up Next navigation, session
    // switch): capture the instances as plain vals so disposal releases
    // exactly those players - never a newer session. Session.release()
    // is idempotent, so the explicit releases in the recreate path above
    // are harmless. Also pause both sessions on ON_STOP (Home/recents or
    // handing off to an external player) so audio never plays behind
    // another app.
    DisposableEffect(exoSession, vlcSession) {
        val exo = exoSession
        val vlc = vlcSession
        val lifecycle = (activity as? ComponentActivity)?.lifecycle
        val observer = object : LifecycleEventObserver {
            override fun onStateChanged(source: androidx.lifecycle.LifecycleOwner, event: Lifecycle.Event) {
                if (event == Lifecycle.Event.ON_STOP) {
                    exo?.pause()
                    vlc?.pause()
                }
            }
        }
        lifecycle?.addObserver(observer)
        onDispose {
            lifecycle?.removeObserver(observer)
            exo?.let {
                ActiveVlcPlayerRegistry.release(it, instanceToken)
                it.release()
            }
            vlc?.let {
                ActiveVlcPlayerRegistry.release(it, instanceToken)
                it.release()
            }
        }
    }

    // Sample the playhead every 2s so auto-recovery resumes from the
    // exact spot playback died at; ~10s of healthy playback resets the
    // auto-retry budget for the next hiccup.
    // Also watchdogs ExoPlayer: if it claims to be playing but position
    // stays at 0 for ~10s (silent decode failure, no error callback),
    // release it and fall back to VLC.
    LaunchedEffect(exoSession) {
        while (true) {
            kotlinx.coroutines.delay(2_000)
            val activeSession = exoSession ?: vlcSession
            when (activeSession) {
                is ExoPlayerSession -> {
                    val pos = activeSession.getCurrentPosition()
                    if (activeSession.isPlaying() && pos > 0L) {
                        lastPositionMs = pos
                        exoStuckTicks = 0
                        if (++healthyTicks >= 5) {
                            healthyTicks = 0
                            autoRetryCount = 0
                        }
                    } else if (activeSession.isPlaying() && pos == 0L) {
                        // ExoPlayer is "playing" but making no progress:
                        // silent decode failure (e.g. HEVC Main 10 without
                        // a decoder). Fall back to VLC after ~10s.
                        if (++exoStuckTicks >= 5) {
                            exoSession?.let {
                                ActiveVlcPlayerRegistry.release(it, instanceToken)
                                it.release()
                            }
                            exoSession = null
                            playerChoice = "vlc"
                        }
                    } else {
                        exoStuckTicks = 0
                    }
                }
                is VlcPlaybackSession -> {
                    if (activeSession.isPlaying() && activeSession.getCurrentPosition() > 0L) {
                        lastPositionMs = activeSession.getCurrentPosition()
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
            val activeSession = exoSession ?: vlcSession
            when (activeSession) {
                is ExoPlayerSession -> {
                    if (activeSession.isPlaying() && activeSession.getDuration() > 0L) {
                        viewModel.saveProgress(item.id, activeSession.getCurrentPosition(), activeSession.getDuration())
                    }
                }
                is VlcPlaybackSession -> {
                    if (activeSession.isPlaying() && activeSession.getDuration() > 0L) {
                        viewModel.saveProgress(item.id, activeSession.getCurrentPosition(), activeSession.getDuration())
                    }
                }
            }
        }
    }


    // Container focus for initial focus
    val containerFocus = remember { FocusRequester() }
    val nextFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    val externalFocus = remember { FocusRequester() }

    // Show the Up Next card as the closing credits start (last ~2 min),
    // instead of waiting for playback to fully end.
    LaunchedEffect(vlcSession) {
        while (true) {
            kotlinx.coroutines.delay(5_000)
            val dur = vlcSession?.getDuration() ?: 0L
            if (nextEpisode != null && dur > 0L && !showNext) {
                val remaining = dur - (vlcSession?.getCurrentPosition() ?: 0L)
                if (remaining in 0..CREDITS_WINDOW_MS) showNext = true
            }
        }
    }

    // When the error panel appears, move remote focus onto its buttons.
    LaunchedEffect(playbackError) {
        if (playbackError.isNotBlank()) {
            runCatching { retryFocus.requestFocus() }
        }
    }

    // Key event handling for D-pad/remote navigation
    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .focusRequester(containerFocus)
            // Any touch-down shows the control bar. Initial pass runs
            // before children and consumes nothing, so buttons still work.
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.any { it.changedToDown() }) pokeControls()
                    }
                }
            }
            .onKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown) pokeControls()
                // While the error panel is up, let key events go to
                // focused button instead of seeking underneath.
                if (playbackError.isNotBlank()) {
                    false
                } else when (event.key) {
                    Key.DirectionLeft -> {
                        // Seek back 10s (ExoPlayer first, then VLC)
                        val currentPos = exoSession?.getCurrentPosition()
                            ?: vlcSession?.getCurrentPosition() ?: 0L
                        exoSession?.seekTo((currentPos - 10_000).coerceAtLeast(0))
                        vlcSession?.seekTo((currentPos - 10_000).coerceAtLeast(0))
                        hint = "-10s"; true
                    }
                    Key.DirectionRight -> {
                        // Seek forward 10s (ExoPlayer first, then VLC)
                        val currentPos = exoSession?.getCurrentPosition()
                            ?: vlcSession?.getCurrentPosition() ?: 0L
                        val dur = exoSession?.getDuration()
                            ?: vlcSession?.getDuration() ?: currentPos
                        exoSession?.seekTo((currentPos + 10_000).coerceAtMost(dur))
                        vlcSession?.seekTo((currentPos + 10_000).coerceAtMost(dur))
                        hint = "+10s"; true
                    }
                    Key.DirectionUp -> {
                        // Audio language dropdown
                        if (audioOptions.size > 1) {
                            showAudioMenu = true
                        } else {
                            hint = "Only one audio track"
                        }
                        true
                    }
                    Key.DirectionDown -> {
                        // Subtitle track cycling not yet wired for VLC primary
                        hint = "Subtitle tracks: use VLC to cycle"; true
                    }
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        // Toggle play/pause: prefer ExoPlayer if present, else VLC
                        if (exoSession?.isPlaying() == true) {
                            exoSession?.pause()
                        } else if (vlcSession?.isPlaying() == true) {
                            vlcSession?.pause()
                        } else if (exoSession != null) {
                            exoSession?.play()
                        } else if (vlcSession != null) {
                            vlcSession?.play()
                        } else {
                            /* no session to toggle */
                        }
                        true
                    }
                    Key.VolumeUp -> {
                        adjustVolume(1); true
                    }
                    Key.VolumeDown -> {
                        adjustVolume(-1); true
                    }
                    else -> false
                }
            }
    ) {
        // Video surface: VLC TextureView managed by VlcPlaybackSession
        AndroidView(
            modifier = Modifier.fillMaxSize().align(Alignment.Center),
            factory = { ctx -> vlcTextureView },
            modifier = Modifier.fillMaxSize()
        )
        if (isBuffering && playbackError.isEmpty()) {
            CircularProgressIndicator(
                modifier = Modifier.align(Alignment.Center).size(56.dp),
                color = Color(0xFFFF6D00),
                strokeWidth = 4.dp
            )
        }

        // Stream-type label for transient (host-streamed) playback, so the
        // viewer can tell a temporary magnet stream from a saved library
        // file on both phone and TV. Library-file playback (non-transient)
        // needs no chip.
        if (transient) {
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

        // Audio-language dropdown, shown whenever the file has more than one
        // audio track. D-pad Up opens it on TV; tap opens it on the phone.
        // English is already preselected (see onTracksChanged / preferred
        // language), this only overrides it.
        if (audioOptions.size > 1 && playbackError.isBlank()) {
            Box(
                Modifier.align(Alignment.TopEnd).padding(16.dp)
            ) {
                Button(
                    onClick = { showAudioMenu = true },
                    shape = RoundedCornerShape(20.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color.Black.copy(alpha = 0.65f),
                        contentColor = Color.White
                    ),
                    modifier = Modifier.tvActivate { showAudioMenu = true }
                ) {
                    val current = audioOptions.firstOrNull { it.selected }?.label
                        ?: "Audio"
                    Text("🌐 $current ▾", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
                DropdownMenu(
                    expanded = showAudioMenu,
                    onDismissRequest = { showAudioMenu = false }
                ) {
                    audioOptions.forEach { option ->
                        DropdownMenuItem(
                            text = {
                                Text((if (option.selected) "✓ " else "") + option.label)
                            },
            onClick = {
                                exoSession?.setAudioTrack(option.index)
                                    ?: vlcSession?.setAudioTrack(option.index)
                                showAudioMenu = false
                            }
                        )
                    }
                }
            }
        }

        // Player choice menu: ExoPlayer / VLC / Auto
        if (showPlayerMenu) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(16.dp)
                    .background(Color.Black.copy(alpha = 0.8f), RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center
            ) {
                Column {
                    Text("Choose player", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = {
                            playerChoice = "exo"
                            showPlayerMenu = false
                        },
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (playerChoice == "exo") Color.Blue else Color.Black.copy(alpha = 0.65f),
                            contentColor = Color.White
                        )
                    ) {
                        Text("ExoPlayer", fontSize = 12.sp)
                    }

                    Spacer(Modifier.height(4.dp))

                    Button(
                        onClick = {
                            playerChoice = "vlc"
                            showPlayerMenu = false
                        },
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (playerChoice == "vlc") Color.Red else Color.Black.copy(alpha = 0.65f),
                            contentColor = Color.White
                        )
                    ) {
                        Text("VLC", fontSize = 12.sp)
                    }

                    Spacer(Modifier.height(4.dp))

                    Button(
                        onClick = {
                            playerChoice = "auto"
                            showPlayerMenu = false
                        },
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (playerChoice == "auto") Color.Green else Color.Black.copy(alpha = 0.65f),
                            contentColor = Color.White
                        )
                    ) {
                        Text("Auto", fontSize = 12.sp)
                    }

                    Spacer(Modifier.height(4.dp))

                    Button(
                        onClick = {
                            playerChoice = "ext"
                            showPlayerMenu = false
                        },
                        shape = RoundedCornerShape(8.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color.Black.copy(alpha = 0.65f),
                            contentColor = Color.White
                        )
                    ) {
                        Text("External", fontSize = 12.sp)
                    }

                    Spacer(Modifier.height(4.dp))

                    // External players (Kodi, VLC app, etc.) - opens the URL
                    // in the best installed external player instead.
                    val externalPlayers = ExternalPlayerDetector.availablePlayers(context)
                    if (externalPlayers.isNotEmpty()) {
                        Text("Or open in an external player:", fontSize = 12.sp, color = TextSecondary)
                        externalPlayers.forEach { player ->
                            Button(
                                onClick = {
                                    showPlayerMenu = false
                                    ExternalPlayerDetector.openInBestInstalledPlayer(context, streamUrl)
                                },
                                shape = RoundedCornerShape(8.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Color.Black.copy(alpha = 0.65f),
                                    contentColor = Color.White
                                )
                            ) {
                                Text("📱 ${player.displayName}", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }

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

        // ---- Bottom control bar: play/pause + current time. Hidden
        // unless touched/D-pad (pokeControls); auto-hides after 3s idle.
        if (controlsVisible && playbackError.isBlank()) {
        Column(
            Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 56.dp)
                .background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(20.dp))
                .padding(horizontal = 40.dp, vertical = 14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    timeText(lastPositionMs),
                    color = Color.White, fontSize = 12.sp,
                    modifier = Modifier.width(50.dp)
                )
                Spacer(Modifier.width(8.dp))
                // Rewind -10s (button) and fast-forward +10s
                Button(
                    onClick = {
                        pokeControls()
                        val cur = exoSession?.getCurrentPosition() ?: vlcSession?.getCurrentPosition() ?: 0L
                        exoSession?.seekTo((cur - 10_000).coerceAtLeast(0))
                        vlcSession?.seekTo((cur - 10_000).coerceAtLeast(0))
                    },
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF444444),
                        contentColor = Color.White
                    ),
                    modifier = Modifier.focusRequester(containerFocus)
                ) {
                    Text("⏪ -10s", fontSize = 14.sp)
                }
                Button(
                    onClick = {
                        pokeControls()
                        val cur = exoSession?.getCurrentPosition() ?: vlcSession?.getCurrentPosition() ?: 0L
                        val dur = exoSession?.getDuration() ?: vlcSession?.getDuration() ?: cur
                        exoSession?.seekTo((cur + 10_000).coerceAtMost(dur))
                        vlcSession?.seekTo((cur + 10_000).coerceAtMost(dur))
                    },
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF444444),
                        contentColor = Color.White
                    ),
                    modifier = Modifier.focusRequester(containerFocus)
                ) {
                    Text("⏩ +10s", fontSize = 14.sp)
                }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = {
                        pokeControls()
                        when {
                            exoSession?.isPlaying() == true -> exoSession?.pause()
                            vlcSession?.isPlaying() == true -> vlcSession?.pause()
                            exoSession != null -> exoSession?.play()
                            vlcSession != null -> vlcSession?.play()
                            else -> { /* no session to toggle */ }
                        }
                    },
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color.Blue,
                        contentColor = Color.White
                    ),
                    modifier = Modifier.focusRequester(containerFocus)
                ) {
                    val isPlayingNow = exoSession?.isPlaying() == true || vlcSession?.isPlaying() == true
                    Text(
                        if (isPlayingNow) "⏸" else "▶",
                        fontSize = 18.sp, fontWeight = FontWeight.Bold
                    )
                }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = {
                        pokeControls()
                        // Cast this stream to the TV over the direct link
                        val castUrl = item.url
                        val title = item.title
                        DirectLink.sendCast(
                            context,
                            """{"cmd":"cast","url":"$castUrl","title":"$title","pos":0}"""
                        )
                    },
                    shape = RoundedCornerShape(16.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF444444),
                        contentColor = Color.White
                    ),
                    modifier = Modifier.focusRequester(containerFocus)
                ) {
                    Text("📺 Cast", fontSize = 14.sp)
                }
            }
        }
    }

        if (playbackError.isNotBlank()) {
            Column(
                Modifier.align(Alignment.Center).padding(24.dp)
                    .background(Color.Black.copy(alpha = 0.8f), RoundedCornerShape(12.dp))
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    "Playback failed", color = Color.White, fontSize = 20.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    playbackError, color = Color(0xFFB3B3B3), fontSize = 14.sp,
                    modifier = Modifier.padding(top = 10.dp)
                )
                Text(
                    "Tap Retry to resume from where it stopped. If it still fails, you can convert to H.264/AAC or open in an external player.",
                    color = Color(0xFFB3B3B3), fontSize = 13.sp,
                    modifier = Modifier.padding(top = 6.dp)
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.padding(top = 12.dp)
                ) {
                    // ▶︎ Retry direct - try ExoPlayer first
                    Button(
                        onClick = {
                            playbackError = ""
                            autoRetryCount = 0
                            lastPositionMs = lastPositionMs
                            when {
                                exoSession != null -> {
                                    runCatching {
                                        exoSession?.seekTo(lastPositionMs)
                                        exoSession?.play()
                                    }
                                }
                                vlcSession != null -> {
                                    runCatching {
                                        vlcSession?.seekTo(lastPositionMs)
                                        vlcSession?.play()
                                    }
                                }
                                else -> { /* no session to retry with */ }
                            }
                        },
                        shape = RoundedCornerShape(8),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE50914), contentColor = Color.White),
                        modifier = Modifier.focusRequester(retryFocus).tvActivate {
                            playbackError = ""
                            autoRetryCount = 0
                            lastPositionMs = lastPositionMs
                            when {
                                exoSession != null -> {
                                    runCatching {
                                        exoSession?.seekTo(lastPositionMs)
                                        exoSession?.play()
                                    }
                                }
                                vlcSession != null -> {
                                    runCatching {
                                        vlcSession?.seekTo(lastPositionMs)
                                        vlcSession?.play()
                                    }
                                }
                                else -> { /* no session to retry with */ }
                            }
                        }
                    ) { Text("↺  Retry", fontSize = 16.sp, fontWeight = FontWeight.Bold) }

                    // Player choice button - opens the ExoPlayer/VLC/Auto/External menu
                    Button(
                        onClick = { showPlayerMenu = true },
                        shape = RoundedCornerShape(8),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3F51B5), contentColor = Color.White),
                        modifier = Modifier.focusRequester(externalFocus).tvActivate { showPlayerMenu = true }
                    ) { Text("🎮  Player", fontSize = 16.sp, fontWeight = FontWeight.Bold) }

                    // VLC fallback button - forces the in-app VLC player now
                    if (vlcSession != null || exoSession == null) {
                        Button(
                            onClick = {
                                playbackError = ""
                                playerChoice = "vlc"
                            },
                            shape = RoundedCornerShape(8),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF6200EE), contentColor = Color.White),
                            modifier = Modifier.focusRequester(externalFocus).tvActivate {
                                playbackError = ""
                                playerChoice = "vlc"
                            }
                        ) { Text("📟  Play with VLC", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                    }

                    // External player buttons based on installed apps
                    if (externalPlayersAvailable.isNotEmpty()) {
                        ExternalPlayerDetector.availablePlayers(context).forEach { player ->
                            Button(
                                onClick = {
                                    playbackError = ""
                                    ExternalPlayerDetector.openInBestInstalledPlayer(context, streamUrl)
                                },
                                shape = RoundedCornerShape(8),
                                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3F51B5), contentColor = Color.White),
                                modifier = Modifier.focusRequester(externalFocus).tvActivate {
                                    playbackError = ""
                                    ExternalPlayerDetector.openInBestInstalledPlayer(context, streamUrl)
                                }
                            ) { Text("📱  Open in ${player.displayName}", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                        }
                    }
                }
            }
        }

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
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFE50914), contentColor = Color.White),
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
    }
}

/** Format milliseconds as MM:SS. */
private fun timeText(ms: Long): String {
    val total = ms.coerceAtLeast(0L)
    val mins = (total / 60_000).coerceAtLeast(0)
    val secs = ((total % 60_000) / 1_000).coerceAtLeast(0)
    return "${mins}:${secsString(secs)}"
}

private fun secsString(s: Long): String {
    val sInt = s.toInt()
    if (sInt < 10) return "0$sInt"
    return "$sInt"
}

/** Try to open [url] in the best installed external player (Kodi, VLC, etc.). */
private fun openInExternalVLC(context: Context, url: String): Boolean {
    return ExternalPlayerDetector.openInBestInstalledPlayer(context, url)
}