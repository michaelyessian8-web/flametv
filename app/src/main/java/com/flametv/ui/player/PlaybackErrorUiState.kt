package com.flametv.ui.player

import android.net.Uri

sealed class PlaybackErrorUiState(
    open val title: String,
    open val message: String,
    open val technicalDetails: String,
    open val canRetry: Boolean = true,
    open val canTryNextSource: Boolean = true,
    open val canOpenSourcePicker: Boolean = true,
    open val canSwitchBackend: Boolean = true
) {
    data class ServerUnreachable(
        val host: String,
        override val technicalDetails: String
    ) : PlaybackErrorUiState(
        title = "Can't reach the server",
        message = "FlameTV couldn't connect to $host. Make sure the server is running and your device is on the right Wi-Fi or hotspot.",
        technicalDetails = technicalDetails
    )

    data class StreamNotFound(
        val host: String,
        override val technicalDetails: String
    ) : PlaybackErrorUiState(
        title = "Stream not available",
        message = "The server couldn't find a playable stream for this title. It may be missing, moved, or the request was invalid.",
        technicalDetails = technicalDetails
    )

    data class Network(
        override val technicalDetails: String
    ) : PlaybackErrorUiState(
        title = "Connection problem",
        message = "The connection dropped or took too long. Check Wi-Fi/internet and try again.",
        technicalDetails = technicalDetails
    )

    data class TorrentStalled(
        override val technicalDetails: String
    ) : PlaybackErrorUiState(
        title = "Torrent stalled",
        message = "This torrent isn't getting enough peers or data to start playing. Try another source.",
        technicalDetails = technicalDetails
    )

    data class UnsupportedCodec(
        val backendLabel: String,
        override val technicalDetails: String
    ) : PlaybackErrorUiState(
        title = "This video format can't play here",
        message = "$backendLabel couldn't decode this video. Try switching players or picking a different source.",
        technicalDetails = technicalDetails
    )

    data class AllSourcesExhausted(
        val triedCount: Int,
        override val technicalDetails: String
    ) : PlaybackErrorUiState(
        title = "No playable source left",
        message = if (triedCount > 0) {
            "FlameTV tried $triedCount source(s) but none worked. Try another source or refresh."
        } else {
            "FlameTV couldn't find a working source for this title."
        },
        technicalDetails = technicalDetails,
        canTryNextSource = false
    )

    data class Generic(
        override val technicalDetails: String
    ) : PlaybackErrorUiState(
        title = "Playback failed",
        message = "Something went wrong while trying to play this video.",
        technicalDetails = technicalDetails
    )
}

object PlaybackErrorMapper {
    fun map(
        raw: String?,
        backend: String,
        activeUrl: String?,
        sourceCount: Int,
        triedCount: Int,
        lastFallbackReason: String?
    ): PlaybackErrorUiState {
        val text = raw.orEmpty().trim()
        val low = text.lowercase()
        val host = hostOf(activeUrl)
        val details = buildString {
            appendLine("Backend: $backend")
            appendLine("Host: ${host.ifBlank { "unknown" }}")
            appendLine("URL: ${maskUrl(activeUrl)}")
            appendLine("Sources tried: $triedCount/$sourceCount")
            if (!lastFallbackReason.isNullOrBlank()) appendLine("Last fallback: $lastFallbackReason")
            if (text.isNotBlank()) append("Error: ${text.take(800)}")
        }.trim()

        return when {
            low.contains("no available player supports") ||
                (low.contains("no") && low.contains("source") && low.contains("left")) ||
                (triedCount >= sourceCount && sourceCount > 0 && low.contains("exhaust")) ->
                PlaybackErrorUiState.AllSourcesExhausted(triedCount = triedCount, technicalDetails = details)

            low.contains("404") || low.contains("not found") || low.contains("http 400") ||
                low.contains("bad request") || low.contains("missing imdb") ->
                PlaybackErrorUiState.StreamNotFound(host = host.ifBlank { "the server" }, technicalDetails = details)

            low.contains("timed out") || low.contains("timeout") ||
                low.contains("unable to resolve host") || low.contains("unknownhost") ||
                low.contains("network") || low.contains("connection reset") ||
                low.contains("offline") || low.contains("socket") ||
                low.contains("failed to connect") && !low.contains("refused") ->
                PlaybackErrorUiState.Network(technicalDetails = details)

            low.contains("connection refused") || low.contains("econnrefused") ||
                low.contains("unreachable") || low.contains("no route to host") ||
                low.contains("failed to connect") ->
                PlaybackErrorUiState.ServerUnreachable(host = host.ifBlank { "the server" }, technicalDetails = details)

            low.contains("stalled") || low.contains("no peers") || low.contains("no seeds") ||
                low.contains("torrent") && (low.contains("dead") || low.contains("timeout")) ->
                PlaybackErrorUiState.TorrentStalled(technicalDetails = details)

            low.contains("decoder") || low.contains("codec") || low.contains("mediacodec") ||
                low.contains("no_exceeds_capabilities") || low.contains("unsupported") ||
                low.contains("hevc") || low.contains("av1") || low.contains("vp9") ->
                PlaybackErrorUiState.UnsupportedCodec(backendLabel = backend, technicalDetails = details)

            text.isBlank() -> PlaybackErrorUiState.Generic(technicalDetails = details)
            else -> PlaybackErrorUiState.Generic(technicalDetails = details)
        }
    }

    fun hostOf(url: String?): String = runCatching {
        val uri = Uri.parse(url ?: return@runCatching "")
        val host = uri.host.orEmpty()
        val port = uri.port
        if (port > 0) "$host:$port" else host
    }.getOrDefault("")

    fun maskUrl(url: String?): String = runCatching {
        val uri = Uri.parse(url ?: return@runCatching "")
        val scheme = uri.scheme ?: "http"
        val host = uri.host ?: return@runCatching (url?.take(120) ?: "")
        val port = if (uri.port > 0) ":${uri.port}" else ""
        val path = uri.path.orEmpty().take(80)
        "$scheme://$host$port$path"
    }.getOrDefault(url?.take(120).orEmpty())
}
