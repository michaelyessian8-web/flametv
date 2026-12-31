package com.flametv.player

import com.flametv.data.network.PrivateHosts
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.Request
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Short parallel HEAD probes for direct candidate URLs so ranking can prefer
 * reachable sources. Never sends credentials to public hosts and refuses
 * plaintext HTTP to public hosts (private/LAN/loopback only).
 *
 * Probes share the singleton playback transport (connection pool, private-host
 * routing, 429/5xx backoff) and are capped at 3 concurrent requests so a large
 * candidate list never triggers TorBox/CDN throttling before playback starts.
 */
object StreamCandidateProber {
    private val maxConcurrentProbes = Semaphore(3)
    private val client = StreamTransport.httpClient.newBuilder()
        .callTimeout(4, TimeUnit.SECONDS)
        .build()

    suspend fun probe(
        candidates: List<StreamCandidate>,
        authHeader: Pair<String, String>? = null
    ): Set<String> = coroutineScope {
        val urls = candidates
            .mapNotNull { it.url?.takeIf { u -> u.isNotBlank() } }
            .distinct()
            .take(8)
        if (urls.isEmpty()) return@coroutineScope emptySet()
        urls.map { url ->
            async(Dispatchers.IO) { url.takeIf { isReachable(it, headersFor(it, authHeader)) } }
        }.awaitAll().filterNotNull().toSet()
    }

    private fun headersFor(
        url: String,
        authHeader: Pair<String, String>?
    ): Map<String, String> = runCatching {
        val parsed = url.toHttpUrlOrNull() ?: return@runCatching emptyMap()
        if (authHeader != null && PrivateHosts.credentialsAllowed(parsed)) {
            mapOf(authHeader)
        } else emptyMap()
    }.getOrDefault(emptyMap())

    private fun isReachable(url: String, headers: Map<String, String>): Boolean = runCatching {
        val parsed = url.toHttpUrlOrNull() ?: return@runCatching false
        if (!parsed.isHttps && !PrivateHosts.isPrivateOrLoopback(parsed.host)) {
            return@runCatching false
        }
        val req = Request.Builder().url(url).head().apply {
            headers.forEach { (k, v) -> header(k, v) }
        }.build()
        maxConcurrentProbes.acquire()
        try {
            client.newCall(req).execute().use { resp ->
                // 2xx/3xx/416/206 mean the endpoint is alive; 401/403 also prove
                // reachability (auth issue is handled at playback time).
                resp.code in 200..499
            }
        } finally {
            maxConcurrentProbes.release()
        }
    }.getOrDefault(false)
}
