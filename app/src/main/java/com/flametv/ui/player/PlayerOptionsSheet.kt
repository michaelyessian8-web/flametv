package com.flametv.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import com.flametv.data.repository.PlayerSettings
import com.flametv.player.isEnglishTrack
import com.flametv.ui.tvActivate
import com.flametv.ui.tvFocusBorder

private val PanelBg = Color(0xF216161C)
private val ChipBg = Color(0xFF2A2A34)
private val ChipSelected = Color(0xFFD32F2F)
private val Muted = Color(0xFFA8A8B5)

/** Full player options sheet: touch and D-pad friendly, with global prefs. */
@Composable
fun PlayerOptionsSheet(
    settings: PlayerSettings,
    backendLabel: String,
    currentSpeed: Float,
    audioNames: List<String>,
    currentAudioIndex: Int,
    subtitleNames: List<String>,
    currentSubtitleIndex: Int,
    onUpdate: (PlayerSettings) -> Unit,
    onSpeedChange: (Float) -> Unit,
    onAudioTrack: (Int) -> Unit,
    onSubtitleTrack: (Int) -> Unit,
    onAspectRatio: (String) -> Unit,
    onStartOver: () -> Unit,
    onSleepTimer: (Int) -> Unit,
    onClose: () -> Unit,
    initialTab: String = "Playback"
) {
    val tabs = listOf("Playback", "Video", "Audio", "Subtitles", "Sources", "Interface")
    var tab by remember {
        mutableStateOf(tabs.firstOrNull { it == initialTab } ?: tabs.first())
    }

    // When the sheet opens, park D-pad focus on the first tab so the remote
    // can immediately navigate the options on TV (otherwise the sheet is
    // unreachable until some other view steals/returns focus).
    val firstTabFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { firstTabFocus.requestFocus() } }

    Box(
        Modifier.fillMaxSize()
            .background(Color(0x99000000))
            .tvActivate(onClose)
            .padding(24.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(
            Modifier.fillMaxHeight().widthIn(max = 860.dp)
                .background(PanelBg, RoundedCornerShape(16.dp))
                .padding(20.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Player Options", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                Text("Backend: $backendLabel", color = Muted, fontSize = 13.sp)
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                tabs.forEachIndexed { index, name ->
                    OptionChip(
                        label = name,
                        selected = tab == name,
                        onClick = { tab = name },
                        modifier = if (index == 0) Modifier.focusRequester(firstTabFocus) else Modifier
                    )
                }
            }
            Column(
                Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState())
                    .padding(top = 14.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                when (tab) {
                    "Playback" -> {
                        ChoiceRow("Playback speed", "Temporary 2x on long-press seek") {
                            listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f).forEach { sp ->
                                OptionChip(
                                    label = "${sp}x",
                                    selected = (currentSpeed - sp) < 0.01f,
                                    onClick = {
                                        onSpeedChange(sp)
                                        onUpdate(settings.copy(playbackSpeed = sp))
                                    }
                                )
                            }
                        }
                        ChoiceRow("Seek step", "Double-tap left/right") {
                            listOf(5, 10, 15, 30).forEach { sec ->
                                OptionChip(
                                    label = "${sec}s",
                                    selected = settings.seekSeconds == sec,
                                    onClick = { onUpdate(settings.copy(seekSeconds = sec)) }
                                )
                            }
                        }
                        ChoiceRow("Sleep timer", "Releases playback at expiry") {
                            listOf(0, 15, 30, 60).forEach { min ->
                                OptionChip(
                                    label = if (min == 0) "Off" else "$min min",
                                    selected = settings.sleepTimerMin == min,
                                    onClick = {
                                        onUpdate(settings.copy(sleepTimerMin = min))
                                        onSleepTimer(min)
                                    }
                                )
                            }
                            OptionChip(
                                label = "End of episode",
                                selected = settings.sleepTimerMin == -1,
                                onClick = {
                                    onUpdate(settings.copy(sleepTimerMin = -1))
                                    onSleepTimer(-1)
                                }
                            )
                        }
                        ToggleRow(
                            "Auto-play next episode",
                            "Countdown with cancel",
                            settings.autoPlayNext
                        ) { onUpdate(settings.copy(autoPlayNext = it)) }
                        OptionChip(
                            label = "Start over from 0:00",
                            selected = false,
                            onClick = { onStartOver(); onClose() }
                        )
                    }
                    "Video" -> {
                        ChoiceRow("Aspect ratio", "Keeps video centered") {
                            listOf("Fit", "Fill", "Zoom", "16:9", "4:3").forEach { mode ->
                                OptionChip(
                                    label = mode,
                                    selected = settings.aspectRatio == mode,
                                    onClick = {
                                        onUpdate(settings.copy(aspectRatio = mode))
                                        onAspectRatio(mode)
                                    }
                                )
                            }
                        }
                        Text(
                            "Hardware/software decoder switching is automatic: ExoPlayer falls back to VLC on decoder errors.",
                            color = Muted, fontSize = 13.sp
                        )
                    }
                    "Audio" -> {
                        // English-only playback: show only English tracks when
                        // present; non-English tracks are never selectable.
                        val englishAudio = audioNames.mapIndexed { idx, name -> idx to name }
                            .filter { isEnglishTrack(it.second) }
                        val audioChoices = englishAudio.ifEmpty {
                            audioNames.mapIndexed { idx, name -> idx to name }
                        }
                        ChoiceRow("Audio track (English forced)", if (audioNames.isEmpty()) "No tracks reported" else "") {
                            if (audioChoices.isEmpty()) {
                                Text("Default", color = Muted, fontSize = 13.sp)
                            } else {
                                audioChoices.forEach { (idx, name) ->
                                    OptionChip(
                                        label = name.take(32),
                                        selected = idx == currentAudioIndex,
                                        onClick = { onAudioTrack(idx) }
                                    )
                                }
                            }
                        }
                        Text(
                            if (englishAudio.isNotEmpty())
                                "English audio is always selected on multi-language videos."
                            else "No English audio track in this file; using default.",
                            color = Muted, fontSize = 13.sp
                        )
                        StepperRow(
                            "Audio delay",
                            "${settings.audioDelayMs} ms",
                            onMinus = { onUpdate(settings.copy(audioDelayMs = (settings.audioDelayMs - 50).coerceAtLeast(-5000))) },
                            onPlus = { onUpdate(settings.copy(audioDelayMs = (settings.audioDelayMs + 50).coerceAtMost(5000))) }
                        )
                        ToggleRow(
                            "Volume boost up to 200%",
                            "Amplifies quiet streams",
                            settings.volumeBoost
                        ) { onUpdate(settings.copy(volumeBoost = it)) }
                    }
                    "Subtitles" -> {
                        val englishSubs = subtitleNames.mapIndexed { idx, name -> idx to name }
                            .filter { isEnglishTrack(it.second) }
                        val subChoices = englishSubs.ifEmpty { emptyList() }
                        ChoiceRow("Subtitle track (English forced)", if (subtitleNames.isEmpty()) "None available" else "") {
                            OptionChip(
                                label = "Off",
                                selected = currentSubtitleIndex < 0,
                                onClick = { onSubtitleTrack(-1) }
                            )
                            subChoices.forEach { (idx, name) ->
                                OptionChip(
                                    label = name.take(32),
                                    selected = idx == currentSubtitleIndex,
                                    onClick = { onSubtitleTrack(idx) }
                                )
                            }
                        }
                        Text(
                            if (englishSubs.isNotEmpty())
                                "Only English subtitles are available for selection."
                            else "No English subtitles in this file.",
                            color = Muted, fontSize = 13.sp
                        )
                        StepperRow(
                            "Subtitle delay",
                            "${settings.subtitleDelayMs} ms",
                            onMinus = { onUpdate(settings.copy(subtitleDelayMs = (settings.subtitleDelayMs - 100).coerceAtLeast(-10000))) },
                            onPlus = { onUpdate(settings.copy(subtitleDelayMs = (settings.subtitleDelayMs + 100).coerceAtMost(10000))) }
                        )
                    }
                    "Sources" -> {
                        ChoiceRow("Preferred quality", "Used for smart source ranking") {
                            listOf("Auto", "4K", "1080p", "720p").forEach { q ->
                                OptionChip(
                                    label = q,
                                    selected = settings.preferredQuality == q,
                                    onClick = { onUpdate(settings.copy(preferredQuality = q)) }
                                )
                            }
                        }
                        ChoiceRow("Default backend", "ExoPlayer is fastest; VLC handles more codecs") {
                            listOf("Auto", "ExoPlayer", "VLC").forEach { b ->
                                OptionChip(
                                    label = b,
                                    selected = settings.defaultBackend == b,
                                    onClick = { onUpdate(settings.copy(defaultBackend = b)) }
                                )
                            }
                        }
                        ToggleRow(
                            "Prefer local library",
                            "Play saved phone files before online sources",
                            settings.preferLocalLibrary
                        ) { onUpdate(settings.copy(preferLocalLibrary = it)) }
                        ToggleRow(
                            "No-rebuffer mode",
                            "Fast start + large ahead-cushion that keeps filling while playing; avoids stalls (bounded by memory/bandwidth)",
                            settings.noRebuffer
                        ) { onUpdate(settings.copy(noRebuffer = it)) }
                        ToggleRow(
                            "Minimal buffer (no precache)",
                            "Tiny in-memory buffer, no disk precache/read-ahead; may re-buffer on slow links",
                            settings.noBuffer
                        ) { onUpdate(settings.copy(noBuffer = it)) }
                        ChoiceRow("Buffer ahead", "Read-ahead cushion; playback starts as soon as data arrives") {
                            listOf(15, 30, 60, 120).forEach { s ->
                                OptionChip(
                                    label = "${s}s",
                                    selected = settings.prebufferSec == s,
                                    onClick = { onUpdate(settings.copy(prebufferSec = s)) }
                                )
                            }
                        }
                        ChoiceRow("Download speed cap", "0 = unlimited") {
                            listOf(0, 2000, 5000, 10000).forEach { kbps ->
                                OptionChip(
                                    label = if (kbps == 0) "Unlimited" else "${kbps / 1000} MB/s",
                                    selected = settings.downloadSpeedCapKbps == kbps,
                                    onClick = { onUpdate(settings.copy(downloadSpeedCapKbps = kbps)) }
                                )
                            }
                        }
                        ToggleRow("Wi-Fi only streaming", "Avoid mobile data", settings.wifiOnly) {
                            onUpdate(settings.copy(wifiOnly = it))
                        }
                    }
                    "Interface" -> {
                        ChoiceRow("Auto-hide controls", "Seconds without interaction") {
                            listOf(3, 5, 10, 0).forEach { sec ->
                                OptionChip(
                                    label = if (sec == 0) "Never" else "${sec}s",
                                    selected = settings.autoHideControlsSec == sec,
                                    onClick = { onUpdate(settings.copy(autoHideControlsSec = sec)) }
                                )
                            }
                        }
                        ToggleRow("Lock controls", "Prevent accidental taps", settings.controlsLocked) {
                            onUpdate(settings.copy(controlsLocked = it))
                        }
                        ToggleRow("Live diagnostics overlay", "Backend, host, buffer, bitrate", settings.showDiagnostics) {
                            onUpdate(settings.copy(showDiagnostics = it))
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                    OptionChip(label = "Close", selected = false, onClick = onClose)
                }
            }
        }
    }
}

@Composable
private fun ChoiceRow(
    title: String,
    subtitle: String = "",
    choices: @Composable () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        if (subtitle.isNotBlank()) Text(subtitle, color = Muted, fontSize = 12.sp)
        // Wrap chips instead of horizontal scrolling: on TV a D-pad cannot
        // reveal chips hidden off-screen in a horizontal scroll row, which
        // made audio/subtitle language choices unselectable.
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) { choices() }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(subtitle, color = Muted, fontSize = 12.sp)
        }
        OptionChip(label = if (checked) "ON" else "OFF", selected = checked, onClick = { onChange(!checked) })
    }
}

@Composable
private fun StepperRow(
    title: String,
    value: String,
    onMinus: () -> Unit,
    onPlus: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OptionChip(label = "−", selected = false, onClick = onMinus)
            Text(value, color = Muted, fontSize = 14.sp)
            OptionChip(label = "+", selected = false, onClick = onPlus)
        }
    }
}

@Composable
private fun OptionChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (selected) ChipSelected else ChipBg,
            contentColor = Color.White
        ),
        modifier = modifier.tvFocusBorder(width = 3.dp, shape = RoundedCornerShape(20.dp)).tvActivate(onClick)
    ) { Text(label, fontSize = 13.sp, maxLines = 1) }
}
