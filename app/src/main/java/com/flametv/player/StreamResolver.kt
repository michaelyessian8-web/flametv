package com.flametv.player

import com.flametv.data.network.StreamClient
import com.flametv.data.network.StreamStatus
import com.flametv.data.repository.ServerSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * Turns a unified [StreamCandidate] into a directly playable source.
 *
 * LIBRARY and HOST_PLAY candidates already carry a URL. A LOCAL_TORRSERVER
 * candidate is resolved lazily, only when selected: the host's /stream/start
 * endpoint (which drives the phone-local TorrServer on loopback) adds the
 * magnet and the status is polled until a proxied Range URL is ready.
 */
object StreamResolver {

    data class Resolved(
        val candidate: StreamCandidate,
        val url: String,
        val headers: Map<String, String>,
        val mime: String?,
        val sessionId: String,
        val fileName: String
    )

    suspend fun resolve(
        settings: ServerSettings,
        candidate: StreamCandidate,
        title: String,
        tmdbId: Int,
        mediaType: String,
        year: Int? = null,
        season: Int? = null,
        episode: Int? = null,
        onStatus: (StreamStatus) -> Unit = {}
    ): Resolved = withContext(Dispatchers.IO) {
        val mediaKey = StreamTransport.SessionUrlCache.mediaKey(
            title, tmdbId, mediaType, season, episode
        )
        // Reuse a fresh TorBox requestdl link for the same torrent/file within
        // this session (2.5 h TTL) instead of resolving the same CDN link again.
        fun rememberOrReuse(url: String): String {
            val fileKey = StreamTransport.SessionUrlCache.fileKey(url) ?: return url
            StreamTransport.SessionUrlCache.find(mediaKey, fileKey)?.let { return it.url }
            StreamTransport.SessionUrlCache.put(
                StreamTransport.SessionUrlCache.Entry(
                    mediaKey = mediaKey,
                    fileKey = fileKey,
                    url = url,
                    provider = candidate.label,
                    quality = candidate.quality.orEmpty()
                )
            )
            return url
        }

        when (candidate.kind) {
            StreamCandidate.Kind.LIBRARY,
            StreamCandidate.Kind.HOST_PLAY -> {
                val url = candidate.url?.takeIf { it.isNotBlank() }
                    ?: throw IllegalStateException("This source has no playable URL")
                val resolvedUrl = rememberOrReuse(url)
                Resolved(
                    candidate = candidate,
                    url = resolvedUrl,
                    headers = candidate.headers,
                    mime = candidate.mime,
                    sessionId = "",
                    fileName = resolvedUrl.substringAfterLast('/').substringBefore('?')
                )
            }
            StreamCandidate.Kind.LOCAL_TORRSERVER -> {
                val magnet = candidate.magnet?.takeIf { it.isNotBlank() }
                    ?: throw IllegalStateException("This torrent source has no magnet")
                var status = StreamClient.start(
                    settings = settings,
                    title = title,
                    tmdbId = tmdbId,
                    mediaType = mediaType,
                    year = year,
                    season = season,
                    episode = episode,
                    hash = null,
                    magnet = magnet,
                    torrentUrl = null
                )
                onStatus(status)
                while (status.id.isNotBlank() && !status.ready && !status.failed && !status.finished) {
                    delay(500)
                    status = StreamClient.status(settings, status.id)
                    onStatus(status)
                }
                if (!status.ready) {
                    if (status.id.isNotBlank()) {
                        runCatching { StreamClient.stop(settings, status.id) }
                    }
                    throw IllegalStateException(
                        status.detail.ifBlank { "No streamable source found" }
                    )
                }
                val url = StreamClient.absoluteUrl(settings, status.path)
                if (url.isBlank()) {
                    throw IllegalStateException("TorrServer returned no playable URL")
                }
                Resolved(
                    candidate = candidate,
                    url = rememberOrReuse(url),
                    headers = candidate.headers,
                    mime = candidate.mime,
                    sessionId = status.id,
                    fileName = status.path.substringAfterLast('/')
                )
            }
        }
    }
}
