package com.flametv.ui.settings

import androidx.compose.ui.graphics.Color
import org.json.JSONObject

/**
 * AI provider status returned by GET /api/ai/status.
 * Never includes the API key.
 */
data class AIStatus(
    val provider: String = "local-only",
    val enabled: Boolean = false,
    val model: String = "(provider default)",
    val health: String = "healthy",
    val failureCount: Int = 0,
    val cooldownUntil: Long? = null,
    val lastError: String? = null,
    val lastOk: Long? = null,
    val latencyMs: Long? = null,
    val timeoutSec: Float = 2.5f,
    val apiUrl: String = ""
) {
    val isHealthy: Boolean get() = health == "healthy"
    val isCooldown: Boolean get() = health == "cooldown"
    val isDisabled: Boolean get() = health == "disabled" || !enabled

    val statusLabel: String get() = when {
        !enabled -> "Local-only fallback"
        health == "healthy" -> "Kilo Gateway • Ready"
        health == "cooldown" -> "Kilo Gateway • Cooldown"
        health == "degraded" -> "Kilo Gateway • Degraded"
        else -> "Kilo Gateway • Unknown"
    }

    val statusColor: Color get() = when {
        !enabled -> Color(0xFF9AA0A6)
        health == "healthy" -> Color(0xFF4CAF50)
        health == "cooldown" -> Color(0xFFF44336)
        health == "degraded" -> Color(0xFFFF9800)
        else -> Color(0xFF9AA0A6)
    }

    companion {
        fun fromJson(json: JSONObject): AIStatus {
            return AIStatus(
                provider = json.optString("provider", "local-only"),
                enabled = json.optBoolean("enabled", false),
                model = json.optString("model", "(provider default)"),
                health = json.optString("health", "healthy"),
                failureCount = json.optInt("failure_count", 0),
                cooldownUntil = json.optLong("cooldown_until", 0L).takeIf { it > 0 },
                lastError = json.optString("last_error").takeIf { it.isNotBlank() },
                lastOk = json.optLong("last_ok", 0L).takeIf { it > 0 },
                latencyMs = json.optLong("latency_ms", -1L).takeIf { it >= 0 },
                timeoutSec = json.optDouble("timeout_sec", 2.5).toFloat(),
                apiUrl = json.optString("api_url", "")
            )
        }
    }
}
