package com.flametv.player

import android.content.Context
import android.net.Uri
import android.os.StatFs
import android.util.Log
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import com.flametv.data.network.PrivateHosts
import com.flametv.server.AppNet
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Shared, memory-bounded HTTP + disk-cache transport for FlameTV playback.
 *
 * - One OkHttpClient with a small connection pool, 15 s connect / 30 s read
 *   timeouts, retry on connection failure, and exponential backoff on 429/5xx
 *   so TorBox/CDN throttling never turns into a playback error.
 * - A single [SimpleCache] capped at 350 MB in [Context.getCacheDir] (Android
 *   may reclaim it under storage pressure), wrapped with
 *   [CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR] so a disk hiccup falls back
 *   to direct network streaming without interrupting playback.
 * - An in-memory session cache for resolved TorBox `requestdl` URLs (2.5 h)
 *   so retries, audio switches and seeks reuse the same CDN link.
 */
object StreamTransport {
    const val CACHE_MAX_BYTES = 350L * 1024 * 1024
    const val MIN_FREE_STORAGE_BYTES = 500L * 1024 * 1024
    const val SESSION_URL_TTL_MS = 150L * 60 * 1000 // 2.5 hours

    private const val CONNECT_TIMEOUT_SEC = 15L
    private const val READ_TIMEOUT_SEC = 30L
    private const val MAX_CONNECTIONS = 5
    private const val KEEP_ALIVE_MIN = 5L
    private const val MAX_BACKOFF_ATTEMPTS = 3
    /** Limit concurrent Range/probe requests opened per CDN origin. */
    private const val PER_ORIGIN_REQUESTS = 3
    private const val MAX_BACKOFF_MS = 1_600L
    private const val USER_AGENT = "FlameTV/1.7.99 (Android; FlameTV)"

    private val backoffCodes = setOf(429, 500, 502, 503, 504)

    @Volatile
    private var cache: SimpleCache? = null

    /** Single pooled HTTP client shared by every playback session. */
    val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(MAX_CONNECTIONS, KEEP_ALIVE_MIN, TimeUnit.MINUTES))
            .retryOnConnectionFailure(true)
            .connectTimeout(CONNECT_TIMEOUT_SEC, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SEC, TimeUnit.SECONDS)
            .proxySelector(AppNet.proxySelector)
            .addInterceptor(StreamGuardInterceptor())
            .build()
    }

    /** HTTP Range/GET requests are issued by Media3's loader threads, never
     *  the main thread. Backoff sleeps therefore happen off-main. */
    private class StreamGuardInterceptor : Interceptor {
        private val originLimiters = ConcurrentHashMap<String, Semaphore>()

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            val url = request.url
            val host = url.host.lowercase(Locale.ROOT)

            // Security invariant: cleartext HTTP only to private/loopback hosts.
            // Credentials (TorBox token, headers) only over HTTPS or private LAN.
            if (!url.isHttps && !PrivateHosts.isPrivateOrLoopback(host)) {
                throw IOException("Cleartext HTTP to public host blocked: $host")
            }

            // Throttle playback Range requests and debrid CDN traffic only;
            // poster/image fetches from the LAN server stay unrestricted.
            val isPlaybackRequest = !request.header("Range").isNullOrBlank() ||
                host.contains("torbox", ignoreCase = true)
            val limiter = if (isPlaybackRequest) {
                originLimiters.getOrPut(
                    "${url.scheme}://$host:${url.port}"
                ) { Semaphore(PER_ORIGIN_REQUESTS) }
            } else null

            var attempt = 0
            while (true) {
                val response = try {
                    limiter?.acquire()
                    try {
                        chain.proceed(request)
                    } finally {
                        // Release once headers are received; the response body
                        // then streams without holding an origin slot.
                        limiter?.release()
                    }
                } catch (e: IOException) {
                    if (attempt >= MAX_BACKOFF_ATTEMPTS) throw e
                    attempt++
                    backoffSleep(attempt)
                    continue
                }

                if (request.method == "GET" && response.code in backoffCodes &&
                    attempt < MAX_BACKOFF_ATTEMPTS
                ) {
                    val retryAfterMs = response.header("Retry-After")
                        ?.toLongOrNull()?.times(1_000L) ?: 0L
                    response.close()
                    attempt++
                    backoffSleep(attempt, retryAfterMs)
                    continue
                }
                return response
            }
        }

        private fun backoffSleep(attempt: Int, retryAfterMs: Long = 0L) {
            // 400 ms, 800 ms, 1600 ms - short enough not to stall playback.
            val delayMs = (400L shl (attempt - 1))
                .coerceAtMost(MAX_BACKOFF_MS)
                .coerceAtLeast(retryAfterMs.coerceAtMost(MAX_BACKOFF_MS))
            Thread.sleep(delayMs)
        }
    }

    /** Upstream OkHttp data source factory with pooled transport and headers. */
    fun okHttpDataSourceFactory(headers: Map<String, String>? = null): OkHttpDataSource.Factory {
        return OkHttpDataSource.Factory(httpClient)
            .setUserAgent(USER_AGENT)
            .apply {
                if (!headers.isNullOrEmpty()) setDefaultRequestProperties(headers)
            }
    }

    /** Bounded SimpleCache in cacheDir, safe against double instantiation. */
    @Synchronized
    fun cache(context: Context): SimpleCache {
        cache?.let { return it }
        val app = context.applicationContext
        val dir = File(app.cacheDir, "media3_stream_cache")
        val dbProvider = StandaloneDatabaseProvider(app)
        maybeClearOnLowStorage(app)
        if (SimpleCache.isCacheFolderLocked(dir)) {
            // A previous process was killed while holding the lock.
            runCatching { SimpleCache.delete(dir, dbProvider) }
        }
        val created = try {
            SimpleCache(
                dir,
                LeastRecentlyUsedCacheEvictor(CACHE_MAX_BYTES),
                dbProvider
            )
        } catch (e: IllegalStateException) {
            // Corrupt/stale index or lock left by an abrupt termination.
            runCatching { dir.listFiles()?.forEach { it.deleteRecursively() } }
            SimpleCache(
                dir,
                LeastRecentlyUsedCacheEvictor(CACHE_MAX_BYTES),
                dbProvider
            )
        }
        cache = created
        return created
    }

    /** Cache-backed data source factory (HTTP/HTTPS only; file:// is handled
     *  by [DefaultDataSource] without touching the cache). */
    fun dataSourceFactory(
        context: Context,
        headers: Map<String, String>? = null
    ): DataSource.Factory {
        val upstream: OkHttpDataSource.Factory = okHttpDataSourceFactory(headers)
        return DefaultDataSource.Factory(
            context.applicationContext,
            CacheDataSource.Factory()
                .setCache(cache(context))
                .setUpstreamDataSourceFactory(upstream)
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        )
    }

    fun cacheSpaceBytes(): Long = cache?.cacheSpace ?: 0L

    /**
     * Best-effort read-ahead: pulls [startByte, endByte) of an HTTP(S) stream
     * through the shared disk cache and discards the bytes, so the player can
     * later read them from disk instead of the network. Used by the ExoPlayer
     * adaptive prefetcher; never on the playback path, so failures are
     * swallowed. The cache key is [androidx.media3.datasource.cache.CacheKeyFactory.DEFAULT]
     * (DataSpec.key ?: URI), the same key the player uses, so the bytes land
     * in the same cache entry.
     */
    fun prefetchBytes(
        context: Context,
        url: String,
        headers: Map<String, String>?,
        startByte: Long,
        endByte: Long
    ): Boolean {
        if (endByte <= startByte) return true
        val dataSource = CacheDataSource.Factory()
            .setCache(cache(context))
            .setUpstreamDataSourceFactory(okHttpDataSourceFactory(headers))
            .createDataSource()
        var fetched = 0L
        try {
            val spec = DataSpec(Uri.parse(url), startByte, endByte - startByte)
            dataSource.open(spec)
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = dataSource.read(buffer, 0, buffer.size)
                if (read < 0) break
                fetched += read
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("StreamTransport", "Prefetch $startByte-$endByte failed", e)
            return false
        } finally {
            runCatching { dataSource.close() }
        }
        return fetched >= endByte - startByte
    }

    /** Clear cached video chunks on demand or when storage is critically low. */
    @Synchronized
    fun clearCache(context: Context) {
        val app = context.applicationContext
        val dir = File(app.cacheDir, "media3_stream_cache")
        cache?.let { existing ->
            runCatching { existing.release() }
            cache = null
        }
        // delete() acquires the cache folder lock briefly to remove index/files.
        runCatching { SimpleCache.delete(dir, StandaloneDatabaseProvider(app)) }
    }

    /** Clear the cache if fewer than 500 MB of device storage are available. */
    @Synchronized
    fun maybeClearOnLowStorage(context: Context) {
        val app = context.applicationContext
        val available = runCatching { StatFs(app.cacheDir.path).availableBytes }
            .getOrDefault(Long.MAX_VALUE)
        if (available < MIN_FREE_STORAGE_BYTES) {
            clearCache(app)
        }
    }

    /** Release the cache (called on app termination) so no DB/lock leaks. */
    @Synchronized
    fun releaseCache() {
        cache?.let { runCatching { it.release() } }
        cache = null
    }

    /**
     * In-memory cache of resolved TorBox `requestdl` HTTPS URLs, keyed by
     * media item + file ID for the active playback session (2.5 h TTL).
     * Avoids repeatedly hitting api.torbox.app for retries/seeks/audio switches.
     */
    object SessionUrlCache {
        data class Entry(
            val mediaKey: String,
            val fileKey: String,
            val url: String,
            val provider: String = "",
            val quality: String = "",
            val expiresAt: Long = System.currentTimeMillis() + SESSION_URL_TTL_MS
        ) {
            fun isFresh(now: Long = System.currentTimeMillis()): Boolean = now < expiresAt
        }

        private val entries = LinkedHashMap<String, Entry>()
        private const val MAX_ENTRIES = 48

        fun mediaKey(
            title: String,
            tmdbId: Int,
            mediaType: String,
            season: Int?,
            episode: Int?
        ): String = "$tmdbId|$mediaType|${season ?: 0}|${episode ?: 0}|${title.trim().lowercase(Locale.ROOT)}"

        /** Stable key for a TorBox requestdl direct link (torrent_id + file_id). */
        fun fileKey(url: String): String? {
            if (!isTorBoxRequestDl(url)) return null
            val uri = runCatching { android.net.Uri.parse(url) }.getOrNull() ?: return null
            val torrentId = uri.getQueryParameter("torrent_id") ?: return null
            val fileId = uri.getQueryParameter("file_id") ?: "0"
            return "$torrentId:$fileId"
        }

        fun isTorBoxRequestDl(url: String): Boolean =
            url.startsWith("https://") &&
                url.contains("api.torbox.app/v1/api/torrents/requestdl", ignoreCase = true)

        @Synchronized
        fun put(entry: Entry) {
            prune()
            entries[entry.mediaKey + "|" + entry.fileKey] = entry
        }

        @Synchronized
        fun find(mediaKey: String, fileKey: String): Entry? {
            val hit = entries[mediaKey + "|" + fileKey] ?: return null
            return if (hit.isFresh()) hit else {
                entries.remove(mediaKey + "|" + fileKey)
                null
            }
        }

        /** Fresh cached URLs for a media item, best (most recent) first. */
        @Synchronized
        fun freshForMedia(mediaKey: String): List<Entry> {
            prune()
            return entries.values
                .filter { it.mediaKey == mediaKey && it.isFresh() }
                .sortedByDescending { it.expiresAt }
        }

        @Synchronized
        fun clear() = entries.clear()

        private fun prune() {
            val now = System.currentTimeMillis()
            entries.entries.removeAll { !it.value.isFresh(now) }
            while (entries.size > MAX_ENTRIES) {
                val oldest = entries.entries.minByOrNull { it.value.expiresAt } ?: break
                entries.remove(oldest.key)
            }
        }
    }
}
