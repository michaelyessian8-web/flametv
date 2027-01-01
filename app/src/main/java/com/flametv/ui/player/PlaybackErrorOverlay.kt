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
                    Button(
                        onClick = onRetry,
                        enabled = !busy,
                        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                        modifier = Modifier.focusRequester(primaryFocus).tvActivate { if (!busy) onRetry() }
                    ) { Text(if (busy) "Retrying…" else "Retry", fontWeight = FontWeight.Bold) }
                }
                if (state.canTryNextSource) {
                    Button(
                        onClick = onNextSource,
                        enabled = !busy,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A2A32), contentColor = Color.White),
                        modifier = Modifier.tvActivate { if (!busy) onNextSource() }
                    ) { Text("Try Next Source") }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (state.canSwitchBackend) {
                    TextButton(onClick = onSwitchBackend, enabled = !busy,
                        modifier = Modifier.tvActivate { if (!busy) onSwitchBackend() }) {
                        Text("Switch player", color = Color(0xFFBFD7FF))
                    }
                }
                if (state.canOpenSourcePicker) {
                    TextButton(onClick = onOpenSources, enabled = !busy,
                        modifier = Modifier.tvActivate { if (!busy) onOpenSources() }) {
                        Text("Source picker", color = Color(0xFFBFD7FF))
                    }
                }
                TextButton(onClick = onBack, modifier = Modifier.tvActivate(onBack)) {
                    Text("Back", color = Color(0xFFCCCCCC))
                }
            }

            TextButton(onClick = { showDetails = !showDetails },
                modifier = Modifier.tvActivate { showDetails = !showDetails }) {
                Text(if (showDetails) "Hide technical details" else "Technical details", color = Color(0xFF9A9AA3))
            }
            if (showDetails) {
                Text(state.technicalDetails, color = Color(0xFF9A9AA3), fontSize = 12.sp, lineHeight = 17.sp)
                TextButton(onClick = { clipboard.setText(AnnotatedString(state.technicalDetails)) },
                    modifier = Modifier.tvActivate { clipboard.setText(AnnotatedString(state.technicalDetails)) }) {
                    Text("Copy details", color = Color(0xFFBFD7FF))
                }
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
            TextButton(onClick = onCancel, modifier = Modifier.tvActivate(onCancel)) {
                Text("Cancel", color = Color(0xFFCCCCCC))
            }
        }
    }
}
