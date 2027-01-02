package com.flametv.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import android.os.Build
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.theme.BackgroundBlack
import com.flametv.ui.theme.FlameRed
import com.flametv.ui.theme.TextSecondary
import com.flametv.ui.tvActivate
import androidx.compose.ui.focus.FocusRequester
import com.flametv.ui.component.FocusOnEntry
import com.flametv.ui.component.TvButton

/**
 * AI & Playback Optimization settings screen.
 *
 * Shows Kilo Gateway provider health and lets the user toggle AI optimization
 * on/off via the host's /api/addons/toggle endpoint (AI enabled/disabled is
 * controlled by AI_API_KEY env on the host; this UI reflects and reports status).
 * All TV/D-pad navigable: focusable rows, visible focus borders, Switch support.
 */
@Composable
fun AISettingsScreen(
    viewModel: LibraryViewModel,
    onBack: () -> Unit
) {
    val aiStatus by viewModel.aiStatus.collectAsState()
    // Capture delegated properties into local vals so smart casts work
    val lastError = aiStatus.lastError
    val latencyMs = aiStatus.latencyMs
    val backFocus = remember { FocusRequester() }
    val refreshFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(250)
        runCatching { refreshFocus.requestFocus() }
    }

    androidx.compose.foundation.layout.Box(
        modifier = Modifier.fillMaxSize().background(BackgroundBlack).padding(16.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TvButton(
                    "←  Back",
                    onClick = onBack,
                    containerColor = Color(0xFF6D6D6E).copy(alpha = 0.7f),
                    contentColor = Color.White,
                    height = 44.dp,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    focusRequester = backFocus
                )
                Text(
                    "AI & Playback Optimization",
                    color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold
                )
                androidx.compose.foundation.layout.Spacer(Modifier.width(48.dp))
            }

            // Summary bar
            Row(
                modifier = Modifier.fillMaxWidth()
                    .background(Color(0xFF1C1C22), RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        aiStatus.statusLabel,
                        color = aiStatus.statusColor, fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "${aiStatus.provider} · ${aiStatus.model}",
                        color = TextSecondary, fontSize = 12.sp
                    )
                }
                if (lastError != null && lastError.isNotBlank()) {
                    Text(
                        "Error: ${lastError.take(60)}",
                        color = Color(0xFFFF8A80), fontSize = 11.sp,
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                }
            }

            // Status detail row
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                StatusChip(
                    label = "Enabled",
                    value = if (aiStatus.enabled) "Yes" else "No (local-only)",
                    ok = aiStatus.enabled
                )
                StatusChip(
                    label = "Health",
                    value = aiStatus.health.capitalize(),
                    ok = aiStatus.isHealthy
                )
                StatusChip(
                    label = "Latency",
                    value = latencyMs?.let { "$it ms" } ?: "—",
                    ok = latencyMs != null && latencyMs > 0
                )
                StatusChip(
                    label = "Failures",
                    value = aiStatus.failureCount.toString(),
                    ok = aiStatus.failureCount == 0
                )
            }

            // Cooldown info
            if (aiStatus.isCooldown) {
                val remaining = aiStatus.cooldownUntil?.let {
                    val secs = ((it - System.currentTimeMillis()) / 1000).coerceAtLeast(0)
                    if (secs > 0) "${secs}s" else "expired"
                } ?: "—"
                Text(
                    "AI in cooldown (circuit breaker). Retries in $remaining.",
                    color = Color(0xFFFF9800), fontSize = 13.sp,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }

            // Refresh button
            TvButton(
                "Refresh AI Status",
                onClick = { viewModel.refreshAIStatus() },
                containerColor = FlameRed,
                contentColor = Color.White,
                modifier = Modifier.fillMaxWidth(),
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                focusRequester = refreshFocus
            )

            // Divider
            androidx.compose.foundation.layout.Box(
                modifier = Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF3A3A44))
                    .padding(vertical = 8.dp)
            )

            Text(
                "AI Provider Details",
                color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 4.dp)
            )

            // Details list
            val context = LocalContext.current
            val appVersion = runCatching {
                val pm = context.packageManager
                val info = pm.getPackageInfo(context.packageName, 0)
                val vc = if (Build.VERSION.SDK_INT >= 28)
                    info.longVersionCode.toString() else info.versionCode.toString()
                "${info.versionName} (build $vc)"
            }.getOrElse { "" }

            LazyColumn(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 4.dp)
            ) {
                items(
                    items = detailRows(aiStatus, appVersion),
                    key = { it.first }
                ) { (label, value, ok) ->
                    DetailRow(
                        label = label,
                        value = value,
                        ok = ok,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }

            // Hint
            Text(
                if (aiStatus.enabled && aiStatus.isHealthy) {
                    "AI optimization is active. Stream candidates are re-ranked via Kilo Gateway."
                } else if (aiStatus.enabled && !aiStatus.isHealthy) {
                    "AI is enabled but unhealthy. Check gateway connectivity or wait out cooldown."
                } else {
                    "AI is disabled (no AI_API_KEY on host). Local heuristic ranking is used."
                },
                color = TextSecondary, fontSize = 12.sp,
                modifier = Modifier.padding(top = 8.dp).fillMaxWidth()
            )
        }
    }
}

private fun detailRows(ai: AIStatus, appVersion: String): List<Triple<String, String, Boolean>> = listOf(
    Triple("Release", appVersion.ifBlank { "unknown" }, true),
    Triple("Provider", ai.provider, true),
    Triple("Model", ai.model, true),
    Triple("API URL", ai.apiUrl.take(60), true),
    Triple("Timeout", "${ai.timeoutSec}s", true),
    Triple("Last OK", if (ai.lastOk != null) "ok" else "never", ai.lastOk != null),
    Triple("Last error", ai.lastError ?: "none", ai.lastError.isNullOrBlank())
)

@Composable
private fun StatusChip(label: String, value: String, ok: Boolean) {
    Column(
        modifier = Modifier
            .padding(horizontal = 4.dp)
            .background(Color(0xFF1C1C22), RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 8.dp)
    ) {
        Text(label, color = TextSecondary, fontSize = 11.sp)
        Text(
            value,
            color = if (ok) Color(0xFF4CAF50) else Color(0xFFFF9800),
            fontSize = 13.sp, fontWeight = FontWeight.Medium
        )
    }
}

@Composable
private fun DetailRow(
    label: String,
    value: String,
    ok: Boolean,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth()
            .padding(vertical = 6.dp)
            .background(Color(0xFF1C1C22), RoundedCornerShape(6.dp)),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label, color = TextSecondary, fontSize = 13.sp,
            modifier = Modifier.width(120.dp)
        )
        Text(
            value,
            color = if (ok) Color.White else Color(0xFFFF9800),
            fontSize = 13.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.fillMaxWidth()
        )
    }
}
