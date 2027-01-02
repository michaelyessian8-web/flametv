package com.flametv.ui.player

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flametv.ui.tvActivate
import androidx.compose.ui.focus.FocusRequester
import com.flametv.ui.component.TvButton

@Composable
fun PlaybackErrorOverlay(
    state: PlaybackErrorUiState,
    busy: Boolean,
    primaryFocus: FocusRequester,
    onRetry: () -> Unit,
    onNextSource: () -> Unit,
    onSwitchBackend: () -> Unit,
    onOpenSources: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val clipboard = LocalClipboardManager.current
    var showDetails by remember(state.technicalDetails) { mutableStateOf(false) }
    val nextFocus = remember { FocusRequester() }
    val switchFocus = remember { FocusRequester() }
    val sourcesFocus = remember { FocusRequester() }
    val backFocus = remember { FocusRequester() }
    val detailsFocus = remember { FocusRequester() }
    val copyFocus = remember { FocusRequester() }
    LaunchedEffect(state.canRetry, state.canTryNextSource, state.canSwitchBackend, state.canOpenSourcePicker, busy) {
        kotlinx.coroutines.delay(150)
        runCatching {
            when {
                state.canRetry && !busy -> primaryFocus.requestFocus()
                state.canTryNextSource && !busy -> nextFocus.requestFocus()
                state.canSwitchBackend && !busy -> switchFocus.requestFocus()
                state.canOpenSourcePicker && !busy -> sourcesFocus.requestFocus()
                else -> backFocus.requestFocus()
            }
        }
    }
    Box(
        modifier
            .widthIn(max = 760.dp)
            .background(Color(0xE6101014), RoundedCornerShape(14.dp))
            .padding(horizontal = 24.dp, vertical = 22.dp)
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(state.title, color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Text(state.message, color = Color(0xFFD8D8D8), fontSize = 15.sp, lineHeight = 22.sp)

            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (state.canRetry) {
                    TvButton(
                        if (busy) "Retrying…" else "Retry",
                        onClick = onRetry,
                        enabled = !busy,
                        containerColor = Color.White,
                        contentColor = Color.Black,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        focusRequester = primaryFocus
                    )
                }
                if (state.canTryNextSource) {
                    TvButton(
                        "Try Next Source",
                        onClick = onNextSource,
                        enabled = !busy,
                        containerColor = Color(0xFF2A2A32),
                        contentColor = Color.White,
                        fontSize = 15.sp,
                        focusRequester = nextFocus
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (state.canSwitchBackend) {
                    TvButton(
                        "Switch player",
                        onClick = onSwitchBackend,
                        enabled = !busy,
                        containerColor = Color(0xFF2A2A32),
                        contentColor = Color(0xFFBFD7FF),
                        fontSize = 13.sp,
                        focusRequester = switchFocus
                    )
                }
                if (state.canOpenSourcePicker) {
                    TvButton(
                        "Source picker",
                        onClick = onOpenSources,
                        enabled = !busy,
                        containerColor = Color(0xFF2A2A32),
                        contentColor = Color(0xFFBFD7FF),
                        fontSize = 13.sp,
                        focusRequester = sourcesFocus
                    )
                }
                TvButton(
                    "Back",
                    onClick = onBack,
                    containerColor = Color(0xFF2A2A32),
                    contentColor = Color(0xFFCCCCCC),
                    fontSize = 13.sp,
                    focusRequester = backFocus
                )
            }

            TvButton(
                if (showDetails) "Hide technical details" else "Technical details",
                onClick = { showDetails = !showDetails },
                containerColor = Color(0xFF2A2A32),
                contentColor = Color(0xFF9A9AA3),
                fontSize = 13.sp,
                focusRequester = detailsFocus
            )
            if (showDetails) {
                Text(state.technicalDetails, color = Color(0xFF9A9AA3), fontSize = 12.sp, lineHeight = 17.sp)
                TvButton(
                    "Copy details",
                    onClick = { clipboard.setText(AnnotatedString(state.technicalDetails)) },
                    containerColor = Color(0xFF2A2A32),
                    contentColor = Color(0xFFBFD7FF),
                    fontSize = 13.sp,
                    focusRequester = copyFocus
                )
            }
        }
    }
}

@Composable
fun PlaybackStatusBanner(
    text: String,
    onCancel: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    Row(
        modifier
            .fillMaxWidth()
            .background(Color(0xCC1A1A20), RoundedCornerShape(10.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(text, color = Color.White, fontSize = 14.sp, modifier = Modifier.weight(1f))
        if (onCancel != null) {
            Spacer(Modifier.height(0.dp))
            TvButton(
                "Cancel",
                onClick = onCancel,
                containerColor = Color(0xFF2A2A32),
                contentColor = Color(0xFFCCCCCC),
                fontSize = 13.sp
            )
        }
    }
}
