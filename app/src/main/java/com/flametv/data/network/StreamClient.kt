package com.flametv.data.network

import com.flametv.data.repository.ServerSettings
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.flametv.server.AppNet
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * "Play now" client for the phone/Termux host's streaming sessions.
 *
 * The TV never downloads anything: the host resolves a torrent and streams
 * it through TorrServer (loopback on the phone, proxied over the host's
 * authenticated :8000 with Range support), prioritising the pieces being
 * read. When playback ends the host drops the torrent and deletes the
 * temporary data ([stop]).
 */
data class StreamStatus(
    val id: String = "",
    val title: String = "",
    val state: String = "idle",
    val detail: String = "",
    val path: String = "",
    val size: Long = 0L,
    val downloaded: Long = 0L,
    val progress: Float = 0f,
    /** Whole-torrent downloaded fraction (best effort from the host). */
    val percent: Float = 0f,
    val rate: Long = 0L,
    val eta: Int = -1,
    val ready: Boolean = false,
    val speed: String = "",
    /** "magnet" (temporary torrent stream) or "library" (saved file). */
    val kind: String = "",
    /** Human-readable stream-type label from the host. */
    val label: String = "",
    /** Free bytes on the phone host (0 = unknown). */
    val freeBytes: Long = 0,
    /** Max bytes available for a new temporary stream (0 = unknown). */
    val budgetBytes: Long = 0
) {
    val failed: Boolean get() = state == "no-source" || state == "error"
    val finished: Boolean get() = state == "stopped"
}

/** One ranked stream source returned by POST /stream/candidates. */
data class StreamCandidate(
    val title: String = "",
    val magnet: String = "",
    val torrentUrl: String = "",
    val source: String = "",
    val score: Int = 0,
    val size: Long = 0,
    val overBudget: Boolean = false,
    val resolution: String = "",
    val codec: String = "",
    val releaseType: String = "",
    val language: String = "",
    val audio: String = ""
) {
    val metaLine: String get() = listOf(
        source, resolution, codec, releaseType, language, audio
    ).filter { it.isNotBlank() }.joinToString(" · ")
}

object StreamClient {

    private val JSON = "application/json; charset=utf-8".toMediaType()

    // Metadata fetch + tracker connect can take a while on a cold torrent,
    // so /stream/start gets a generous read timeout.
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .proxySelector(AppNet.proxySelector)
        .build()

    /**
     * Resolve the active server base URL. If a remote (internet) URL is
     * configured, ping the primary (local) URL first with a short timeout;
     * on failure fall back to the remote URL. Result is cached for 30s to
     * avoid repeated health checks on every request.
     */
    private var cachedBase: Pair<String, Long> = "" to 0L

    private fun base(settings: ServerSettings): HttpUrl {
        val primary = settings.serverUrl.trim().trimEnd('/')
        val remote = settings.remoteServerUrl.trim().trimEnd('/')
        val now = System.currentTimeMillis()
        // Cache hit (30s TTL).
        if (cachedBase.first.isNotBlank() && now - cachedBase.second < 30_000) {
            val cached = cachedBase.first.toHttpUrlOrNull()
            if (cached != null) return cached
        }
        var url = primary
        if (url.isBlank()) {
            url = "127.0.0.1:8000"
        }
        // If a remote URL is configured and the primary is not loopback,
        // probe the primary with a short timeout; fall back to remote on failure.
        if (remote.isNotBlank() && !primary.startsWith("127.") && !primary.startsWith("localhost")) {
            if (!isReachable(url, 1500)) {
                url = remote
            }
        }
        val resolved = url.toHttpUrlOrNull() ?: throw IllegalStateException(
            "Invalid server URL: $url"
        )
        cachedBase = url to now
        return resolved
    }

    /** Quick reachability probe (HEAD /healthz) with the given timeout. */
    private fun isReachable(baseUrl: String, timeoutMs: Int): Boolean {
        return try {
            val u = (if (baseUrl.startsWith("http")) baseUrl else "http://$baseUrl") + "/healthz"
            val conn = java.net.URL(u).openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.requestMethod = "HEAD"
            conn.connect()
            val code = conn.responseCode
            conn.disconnect()
            code in 200..399
        } catch (e: Exception) {
            false
        }
    }

    private fun request(
        settings: ServerSettings,
        url: HttpUrl,
        body: String? = null
    ): Request.Builder {
        val builder = Request.Builder().url(url)
        val token = settings.serverAuthToken.trim()
        if (token.isNotEmpty()) {
            // Shared secret with the host server; required by the
            // token-gated endpoints (e.g. /api/torbox/device/token).
            builder.header("Authorization", "Bearer $token")
        } else if (settings.username.isNotBlank() &&
            PrivateHosts.credentialsAllowed(url)
        ) {
            builder.header(
                "Authorization",
                Credentials.basic(settings.username, settings.password)
            )
        }
        if (body != null) {
            builder.post(body.toRequestBody(JSON))
        }
        return builder
    }

    private fun parse(raw: String): StreamStatus {
        val json = JSONObject(raw)
        return StreamStatus(
            id = json.optString("id"),
            title = json.optString("title"),
            state = json.optString("state", "idle"),
            detail = json.optString("detail"),
            path = json.optString("path"),
            size = json.optLong("size"),
            downloaded = json.optLong("downloaded"),
            progress = json.optDouble("progress", 0.0).toFloat(),
            percent = json.optDouble("percent", 0.0).toFloat(),
            rate = json.optLong("rate"),
            eta = json.optInt("eta", -1),
            ready = json.optBoolean("ready", false),
            speed = json.optString("speed"),
            kind = json.optString("kind"),
            label = json.optString("label"),
            freeBytes = json.optLong("freeBytes"),
            budgetBytes = json.optLong("budgetBytes")
        )
    }

    private fun execute(builder: Request.Builder, timeoutSeconds: Long): StreamStatus {
        client.newBuilder().readTimeout(timeoutSeconds, TimeUnit.SECONDS).build()
            .newCall(builder.build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IllegalStateException(
                        "Server ${response.code}: " + body.take(180)
                    )
                }
                return parse(body)
            }
    }

    /**
     * Ask the host to search all configured sources for this title and
     * return the ranked candidates (best first) plus the host's detail
     * message. Throws on HTTP errors (e.g. an older host without
     * /stream/candidates) so callers can fall back to a direct [start].
     */
    fun candidates(
        settings: ServerSettings,
        title: String,
        tmdbId: Int,
        mediaType: String,
        year: Int?,
        season: Int? = null,
        episode: Int? = null
    ): Pair<List<StreamCandidate>, String> {
        val payload = JSONObject()
            .put("title", title)
            .put("tmdbId", tmdbId)
            .put("mediaType", mediaType)
        year?.let { payload.put("year", it) }
        season?.let { payload.put("season", it) }
        episode?.let { payload.put("episode", it) }
        val url = base(settings).newBuilder()
            .addPathSegment("stream").addPathSegment("candidates").build()
        val raw = client.newBuilder().readTimeout(90, TimeUnit.SECONDS).build()
            .newCall(request(settings, url, payload.toString()).build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IllegalStateException("Server ${response.code}: " + body.take(180))
                }
                body
            }
        val obj = JSONObject(raw)
        val arr = obj.optJSONArray("candidates") ?: org.json.JSONArray()
        val list = (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            StreamCandidate(
                title = o.optString("title"),
                magnet = o.optString("magnet"),
                torrentUrl = o.optString("torrentUrl"),
                source = o.optString("source"),
                score = o.optInt("score"),
                size = o.optLong("size"),
                overBudget = o.optBoolean("overBudget"),
                resolution = o.optString("resolution"),
                codec = o.optString("codec"),
                releaseType = o.optString("releaseType"),
                language = o.optString("language"),
                audio = o.optString("audio")
            )
        }
        return list to obj.optString("detail")
    }

    /** Ask the host to find and start streaming a TMDB title. */
    fun start(
        settings: ServerSettings,
        title: String,
        tmdbId: Int,
        mediaType: String,
        year: Int?,
        season: Int? = null,
        episode: Int? = null,
        /** User-pasted magnet / .torrent URL, when the caller has one. */
        magnet: String? = null,
        torrentUrl: String? = null,
        /** Existing host torrent hash (incomplete library title): attaches
         *  playback to that download instead of resolving a new source. */
        hash: String? = null
    ): StreamStatus {
        val payload = JSONObject()
            .put("title", title)
            .put("tmdbId", tmdbId)
            .put("mediaType", mediaType)
        year?.let { payload.put("year", it) }
        season?.let { payload.put("season", it) }
        episode?.let { payload.put("episode", it) }
        magnet?.takeIf { it.isNotBlank() }?.let { payload.put("magnet", it) }
        torrentUrl?.takeIf { it.isNotBlank() }?.let { payload.put("torrentUrl", it) }
        hash?.takeIf { it.isNotBlank() }?.let { payload.put("hash", it) }
        val url = base(settings).newBuilder()
            .addPathSegment("stream").addPathSegment("start").build()
        return execute(request(settings, url, payload.toString()), 90)
    }

    fun status(settings: ServerSettings, id: String): StreamStatus {
        val url = base(settings).newBuilder()
            .addPathSegment("stream").addPathSegment("status")
            .addQueryParameter("id", id).build()
        return execute(request(settings, url), 20)
    }

    /** Stops the session and deletes the host's temporary copy. */
    fun stop(settings: ServerSettings, id: String) {
        if (id.isBlank()) return
        val url = base(settings).newBuilder()
            .addPathSegment("stream").addPathSegment("stop").build()
        val payload = JSONObject().put("id", id).toString()
        execute(request(settings, url, payload), 20)
    }

    /** Resolves a stream-relative path against the configured server.
     *  External http(s) URLs are returned as-is (the server already
     *  resolved them to a full https:// URL via /api/resolve). */
    fun absoluteUrl(settings: ServerSettings, path: String): String {
        if (path.isBlank()) return ""
        if (path.startsWith("http://") || path.startsWith("https://")) return path
        return base(settings).newBuilder()
            .addEncodedPathSegments(path.trimStart('/'))
            .build()
            .toString()
    }

    /** One candidate from the host's /api/resolve `streams` array. The
     *  client tries them in order and moves to the next when a torrent is
     *  dead (no data / player error). */
    data class ResolvedCandidate(
        val url: String = "",
        val magnet: String = "",
        val headers: Map<String, String> = emptyMap(),
        val provider: String = "",
        val quality: String = ""
    )

    /** Result of an /api/resolve call: the winning stream URL plus the
     *  response headers (Referer, User-Agent, Authorization, Cookie),
     *  any subtitles returned by the host, and provider/quality labels. */
    data class ResolvedStream(
        val streamUrl: String,
        val headers: Map<String, String>,
        val subtitles: List<Map<String, String>>,
        val provider: String = "",
        val quality: String = "",
        /** Magnet link when the host resolved a torrent (Orion) instead
         *  of a direct http(s) URL: play via the TorrServer stream flow. */
        val magnet: String = "",
        /** Every candidate the host returned, best first. The first entry
         *  mirrors streamUrl/magnet for backward compatibility. */
        val candidates: List<ResolvedCandidate> = emptyList()
    )

    /**
     * Resolve a title via the host's /api/resolve endpoint (Orion + yt-dlp on the host, English audio filtered). Returns the winning
     * https:// URL plus headers/subtitles/provider/quality, or throws when the host
     * reports no English stream.
     */
    fun resolveExternal(
        settings: ServerSettings,
        title: String,
        tmdbId: Int,
        mediaType: String,
        year: Int?,
        season: Int? = null,
        episode: Int? = null,
        imdbId: String? = null,
        timeoutSec: Long = 60
    ): ResolvedStream {
        val json = resolveExternalRaw(
            settings, title, tmdbId, mediaType, year, season, episode, imdbId, timeoutSec
        )
        val streamUrl = json.optString("streamUrl")
        val magnet = json.optString("magnet")
        val headers = json.optJSONObject("headers")
        val headerMap = HashMap<String, String>()
        if (headers != null) {
            val hs = headers.keys()
            while (hs.hasNext()) {
                val k = hs.next()
                headerMap[k] = headers.getString(k)
            }
        }
        val subs = ArrayList<Map<String, String>>()
        val arr = json.optJSONArray("subtitles") ?: org.json.JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val m = HashMap<String, String>()
            val ks = o.keys()
            while (ks.hasNext()) {
                val k = ks.next()
                m[k] = o.getString(k)
            }
            subs.add(m)
        }
        val provider = json.optString("provider")
        val quality = json.optString("quality")
        val candidates = parseResolvedCandidates(
            json, headerMap, provider, quality, streamUrl, magnet
        )
        val winner = candidates.firstOrNull { it.url.isNotBlank() || it.magnet.isNotBlank() }
            ?: throw IllegalStateException(
                json.optString("error").ifBlank { "no stream found" }
            )
        return ResolvedStream(
            streamUrl = winner.url.ifBlank { streamUrl },
            headers = winner.headers.ifEmpty { headerMap },
            subtitles = subs,
            provider = winner.provider.ifBlank { provider },
            quality = winner.quality.ifBlank { quality },
            magnet = winner.magnet,
            candidates = candidates
        )
    }

    /** Parse the optional `streams` array from /api/resolve. When the
     *  host returns none (older server), a single candidate is built from
     *  the top-level streamUrl/magnet. */
    private fun parseResolvedCandidates(
        json: JSONObject,
        fallbackHeaders: Map<String, String>,
        fallbackProvider: String,
        fallbackQuality: String,
        fallbackUrl: String,
        fallbackMagnet: String
    ): List<ResolvedCandidate> {
        val arr = json.optJSONArray("streams")
        if (arr == null || arr.length() == 0) {
            return listOf(ResolvedCandidate(
                fallbackUrl, fallbackMagnet, fallbackHeaders,
                fallbackProvider, fallbackQuality
            ))
        }
        val out = ArrayList<ResolvedCandidate>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = o.optString("url")
            val magnet = o.optString("magnet")
            if (url.isBlank() && magnet.isBlank()) continue
            val headers = HashMap<String, String>()
            o.optJSONObject("headers")?.let { h ->
                val keys = h.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    headers[k] = h.getString(k)
                }
            }
            out.add(ResolvedCandidate(
                url = url,
                magnet = magnet,
                headers = headers,
                provider = o.optString("provider").ifBlank { o.optString("name") },
                quality = o.optString("quality").ifBlank { o.optString("title") }
            ))
        }
        return if (out.isEmpty()) {
            listOf(ResolvedCandidate(
                fallbackUrl, fallbackMagnet, fallbackHeaders,
                fallbackProvider, fallbackQuality
            ))
        } else out
    }

    /** GET /api/resolve with JSON parsing (returns the raw body). */
    fun resolveExternalRaw(
        settings: ServerSettings,
        title: String,
        tmdbId: Int,
        mediaType: String,
        year: Int?,
        season: Int? = null,
        episode: Int? = null,
        imdbId: String? = null,
        timeoutSec: Long = 20
    ): JSONObject {
        val params = LinkedHashMap<String, String>()
        params["title"] = title
        params["mediaType"] = mediaType
        params["tmdbId"] = tmdbId.toString()
        year?.let { params["year"] = it.toString() }
        season?.let { params["season"] = it.toString() }
        episode?.let { params["episode"] = it.toString() }
        imdbId?.takeIf { it.isNotBlank() }?.let { params["imdbId"] = it }
        val urlBuilder = base(settings).newBuilder()
            .addPathSegment("api").addPathSegment("resolve").build()
            .newBuilder()
        params.forEach { (k, v) -> urlBuilder.addQueryParameter(k, v) }
        val url = urlBuilder.build()
        val raw = client.newBuilder().readTimeout(timeoutSec, TimeUnit.SECONDS).build()
            .newCall(request(settings, url).build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IllegalStateException("Server ${response.code}: " + body.take(180))
                }
                return JSONObject(body)
            }
    }

    /** GET /api/addons - returns configured Stremio stream sources and health. */
    fun addons(settings: ServerSettings): JSONObject {
        val url = base(settings).newBuilder()
            .addPathSegment("api").addPathSegment("addons").build()
        val raw = client.newBuilder().readTimeout(10, TimeUnit.SECONDS).build()
            .newCall(request(settings, url).build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IllegalStateException("Server ${response.code}: " + body.take(180))
                }
                return JSONObject(body)
            }
    }

    /** GET /api/torbox/device/start — start TorBox device-code auth. */
    fun torboxDeviceStart(settings: ServerSettings): JSONObject {
        val url = base(settings).newBuilder()
            .addPathSegment("api").addPathSegment("torbox").addPathSegment("device").addPathSegment("start").build()
        val raw = client.newBuilder().readTimeout(10, TimeUnit.SECONDS).build()
            .newCall(request(settings, url).build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IllegalStateException("Server ${response.code}: " + body.take(180))
                }
                return JSONObject(body)
            }
    }

    /** POST /api/torbox/device/token — poll for the device-code token. */
    fun torboxDeviceToken(settings: ServerSettings, deviceCode: String): JSONObject {
        val url = base(settings).newBuilder()
            .addPathSegment("api").addPathSegment("torbox").addPathSegment("device").addPathSegment("token").build()
        val body = org.json.JSONObject().put("device_code", deviceCode)
        val req = request(settings, url).post(
            okhttp3.RequestBody.create(
                JSON,
                body.toString()
            )
        ).build()
        val raw = client.newBuilder().readTimeout(10, TimeUnit.SECONDS).build()
            .newCall(req).execute().use { response ->
                val b = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IllegalStateException("Server ${response.code}: " + b.take(180))
                }
                return JSONObject(b)
            }
    }

    /** GET /api/torbox/device/status — check if TorBox is authenticated. */
    fun torboxDeviceStatus(settings: ServerSettings): JSONObject {
        val url = base(settings).newBuilder()
            .addPathSegment("api").addPathSegment("torbox").addPathSegment("device").addPathSegment("status").build()
        val raw = client.newBuilder().readTimeout(10, TimeUnit.SECONDS).build()
            .newCall(request(settings, url).build()).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    throw IllegalStateException("Server ${response.code}: " + body.take(180))
                }
                return JSONObject(body)
            }
    }

    /** GET /api/ai/status - returns AI provider health (never the API key).
     *  Bypasses the 30s base cache so a stale serverUrl can't cause a 404.
     *  Tries the known-good LAN host first, then the configured/remote hosts.
     */
    fun aiStatus(settings: ServerSettings): JSONObject {
        val hosts = buildList {
            add("192.168.50.1:8000")
            add(settings.serverUrl.trim().ifBlank { "" })
            add(settings.remoteServerUrl.trim().ifBlank { "" })
        }.map { it.trimEnd('/') }
            .filter { it.isNotBlank() }
            .distinct()
        var lastError: Exception? = null
        for (h in hosts) {
            val candidate = if (h.startsWith("http://") || h.startsWith("https://")) h else "http://$h"
            val url = candidate.toHttpUrlOrNull()
                ?.newBuilder()
                ?.addPathSegment("api")
                ?.addPathSegment("ai")
                ?.addPathSegment("status")
                ?.build()
                ?: continue
            try {
                val raw = client.newBuilder().readTimeout(20, TimeUnit.SECONDS).build()
                    .newCall(request(settings, url).build()).execute().use { response ->
                        val body = response.body?.string().orEmpty()
                        if (!response.isSuccessful) {
                            throw IllegalStateException("Server ${response.code}: " + body.take(180))
                        }
                        return JSONObject(body)
                    }
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: IllegalStateException("AI status unavailable")
    }
}
