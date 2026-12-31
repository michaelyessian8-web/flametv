package com.flametv.data.repository

import com.flametv.data.database.MediaItemDao
import com.flametv.data.database.MediaItemEntity
import com.flametv.data.network.PrivateHosts
import com.flametv.data.network.TmdbClient
import com.flametv.data.network.VirtualFolderCrawler
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.flametv.server.AppNet
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import com.flametv.data.parser.TorrentFilenameParser
import com.flametv.server.FlameServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * Sync flow:
 *  1. Crawl the LAN virtual folder (HTML index pages only - no video bytes).
 *  2. Parse torrent filenames -> title/year/season/episode, group episodes as TV.
 *  3. Upsert rows into Room (preserving watch progress for unchanged URLs).
 *  4. Enrich with TMDB posters/backdrops/overviews + per-episode stills/titles.
 */
class MediaRepository(private val dao: MediaItemDao) {

    fun observeAll(): Flow<List<MediaItemEntity>> = dao.observeAll()
    fun observeMovies(): Flow<List<MediaItemEntity>> = dao.observeMovies()
    fun observeEpisodes(): Flow<List<MediaItemEntity>> = dao.observeEpisodes()
    fun observeContinueWatching(): Flow<List<MediaItemEntity>> = dao.observeContinueWatching()
    fun observeRecentlyAdded(): Flow<List<MediaItemEntity>> = dao.observeRecentlyAdded()
    fun observeShowEpisodes(tmdbId: Int?, title: String): Flow<List<MediaItemEntity>> =
        dao.observeShowEpisodes(tmdbId, title)
    fun observeShowSeasons(tmdbId: Int?, title: String): Flow<List<Int>> =
        dao.observeShowSeasons(tmdbId, title)
    fun observeById(id: Int): Flow<List<MediaItemEntity>> =
        dao.observeAll() // filtered in UI by id; simple + keeps a single source of truth

    suspend fun getById(id: Int): MediaItemEntity? = dao.getById(id)

    suspend fun saveProgress(id: Int, positionMs: Long, durationMs: Long) =
        dao.updateProgress(id, positionMs, durationMs)

    /** Next episode (same show, next season/episode) for the "Next Episode" prompt. */
    suspend fun findNextEpisode(current: MediaItemEntity): MediaItemEntity? {
        if (!current.isTv) return null
        val sorted = dao.observeShowEpisodes(current.tmdbId, current.title).first()
            .sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))
        val idx = sorted.indexOfFirst { it.id == current.id }
        return sorted.getOrNull(idx + 1)
    }

    suspend fun syncVirtualFolder(
        serverUrl: String,
        username: String,
        password: String,
        tmdbApiKey: String,
        onProgress: (String) -> Unit = {}
    ): Int = withContext(Dispatchers.IO) {
        // One prewired server everywhere: a cross-device :8100 URL (old
        // saved/discovered embedded server) is canonicalized to the
        // unified :8000 server on the same host before crawling, so the
        // library always includes incomplete titles + Play-now support.
        val serverUrl = FlameServer.normalize(serverUrl)
        require(serverUrl.isNotBlank()) { "Enter your server URL first (e.g. http://192.168.1.20:8000)" }
        val parsedUrl = serverUrl.trim().toHttpUrlOrNull()
        require(parsedUrl != null) { "Invalid server URL: $serverUrl" }
        // Refuse plaintext HTTP to the internet: credentials (and the
        // stream itself) would travel unencrypted. http:// is for
        // home-LAN addresses only; anything public must use https://.
        require(parsedUrl.isHttps || PrivateHosts.isPrivateOrLoopback(parsedUrl.host)) {
            "Refusing insecure http:// to a non-LAN address ($serverUrl). " +
                "Use https:// for internet servers, or a 192.168.x.x address for your home server."
        }
        onProgress("Scanning virtual folder…")
        val discovered = VirtualFolderCrawler(username, password).crawl(serverUrl)
        onProgress("Found ${discovered.size} video file(s). Indexing…")

        val now = System.currentTimeMillis()
        val currentHost = parsedUrl.host

        // Rewrite stale URLs from old server IPs to the current server's host,
        // preserving progress/TMDB metadata. Matches by fileName so a file that
        // moved from http://192.168.12.209:8000/file.mkv to
        // http://192.168.50.1:8000/file.mkv keeps its row instead of orphaning
        // the old entry and creating a duplicate.
        val existingByFileName = dao.getAll().associateBy { it.fileName }
        for (file in discovered) {
            val existing = existingByFileName[file.fileName]
            if (existing != null && existing.url != file.url) {
                val existingHost = runCatching { java.net.URI(existing.url).host }.getOrNull()
                if (existingHost != null && existingHost != currentHost) {
                    dao.update(existing.copy(url = file.url))
                }
            }
        }

        val completeItems = discovered.map { file ->
            val parsed = TorrentFilenameParser.parse(file.fileName)
            val existing = dao.getByUrl(file.url)
            MediaItemEntity(
                id = existing?.id ?: 0,
                url = file.url,
                subtitleUrl = file.subtitleUrl,
                fileName = file.fileName,
                title = parsed.title,
                year = existing?.year ?: parsed.year,
                season = parsed.season,
                episode = parsed.episode,
                isTv = parsed.isTv,
                tmdbId = existing?.tmdbId,
                overview = existing?.overview ?: "",
                posterUrl = existing?.posterUrl ?: "",
                backdropUrl = existing?.backdropUrl ?: "",
                rating = existing?.rating ?: 0f,
                episodeTitle = existing?.episodeTitle ?: "",
                episodeOverview = existing?.episodeOverview ?: "",
                episodeStillUrl = existing?.episodeStillUrl ?: "",
                positionMs = existing?.positionMs ?: 0L,
                durationMs = existing?.durationMs ?: 0L,
                lastPlayedAt = existing?.lastPlayedAt ?: 0L,
                addedAt = existing?.addedAt ?: now
            )
        }
        // In-progress host downloads are library titles too: show them (not
        // just completed ones) so they can be selected and streamed early.
        val incompleteItems = fetchIncompleteItems(
            serverUrl.trim().trimEnd('/'), username, password, completeItems, now
        )
        val items = completeItems + incompleteItems
        if (items.isNotEmpty()) dao.insertAll(items)
        if (items.isNotEmpty()) {
            // Prune only THIS host's stale URLs. A global deleteMissing
            // wiped titles indexed from another server (e.g. switching
            // the phone from its own Termux folder to the LAN library
            // host deleted all phone-downloaded titles from the index).
            val keep = items.map { it.url }.toSet()
            val stale = dao.allUrls().filter { url ->
                url !in keep && runCatching { java.net.URI(url).host }.getOrNull() == parsedUrl.host
            }
            if (stale.isNotEmpty()) dao.deleteByUrls(stale)
        }

        if (tmdbApiKey.isNotBlank()) {
            onProgress("Fetching TMDB artwork…")
            enrichWithTmdb(items, tmdbApiKey, onProgress)
            onProgress("Sync complete.")
        } else {
            onProgress("Indexed ${items.size} file(s). Add a free TMDB API key for artwork.")
        }
        items.size
    }

    /**
     * Fetches the host's torrent list (`/library/torrents`) and turns every
     * still-downloading, streamable title into a library row marked
     * incomplete. Completed torrents are skipped (the folder crawl already
     * yields them), as are CAM releases and titles whose completed file is
     * already discovered.
     */
    private suspend fun fetchIncompleteItems(
        baseUrl: String,
        username: String,
        password: String,
        completeItems: List<MediaItemEntity>,
        now: Long
    ): List<MediaItemEntity> = runCatching {
        val url = "$baseUrl/library/torrents".toHttpUrlOrNull() ?: return emptyList()
        val builder = Request.Builder().url(url)
        if (username.isNotBlank() && PrivateHosts.credentialsAllowed(url)) {
            builder.header("Authorization", Credentials.basic(username, password))
        }
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .proxySelector(AppNet.proxySelector)
            .build()
            .newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                val arr = JSONObject(resp.body?.string().orEmpty())
                    .optJSONArray("torrents") ?: return emptyList()
                val out = mutableListOf<MediaItemEntity>()
                for (i in 0 until arr.length()) {
                    val t = arr.optJSONObject(i) ?: continue
                    if (t.optBoolean("complete")) continue
                    val hash = t.optString("hash")
                    if (hash.isBlank()) continue
                    val file = t.optString("file").ifBlank { t.optString("name") }
                    val fileName = file.substringAfterLast('/')
                    if (fileName.isBlank() || TorrentFilenameParser.isCamRelease(fileName)) {
                        continue
                    }
                    val parsed = TorrentFilenameParser.parse(fileName)
                    val alreadyComplete = completeItems.any { c ->
                        c.title.equals(parsed.title, ignoreCase = true) &&
                            c.year == parsed.year && c.season == parsed.season &&
                            c.episode == parsed.episode
                    }
                    if (alreadyComplete) continue
                    val streamUrl = "stream://$hash"
                    val existing = dao.getByUrl(streamUrl)
                    out.add(
                        MediaItemEntity(
                            id = existing?.id ?: 0,
                            url = streamUrl,
                            fileName = fileName,
                            title = parsed.title,
                            year = existing?.year ?: parsed.year,
                            season = parsed.season,
                            episode = parsed.episode,
                            isTv = parsed.isTv,
                            tmdbId = existing?.tmdbId,
                            overview = existing?.overview ?: "",
                            posterUrl = existing?.posterUrl ?: "",
                            backdropUrl = existing?.backdropUrl ?: "",
                            rating = existing?.rating ?: 0f,
                            episodeTitle = existing?.episodeTitle ?: "",
                            episodeOverview = existing?.episodeOverview ?: "",
                            episodeStillUrl = existing?.episodeStillUrl ?: "",
                            addedAt = existing?.addedAt ?: now,
                            incomplete = true,
                            streamHash = hash,
                            downloadPercent = t.optDouble("percent", 0.0).toFloat()
                                .coerceIn(0f, 1f)
                        )
                    )
                }
                out
            }
    }.getOrDefault(emptyList())

    /** TMDB id -> IMDb id (tt...), which Stremio addons key on. Null if unknown/offline. */
    suspend fun imdbIdFor(tmdbId: Int, isTv: Boolean, apiKey: String): String? =
        withContext(Dispatchers.IO) {
            if (apiKey.isBlank()) return@withContext null
            runCatching {
                val kind = if (isTv) "tv" else "movie"
                val url = "https://api.themoviedb.org/3/$kind/$tmdbId/external_ids".toHttpUrlOrNull()
                    ?.newBuilder()?.addQueryParameter("api_key", apiKey)?.build()
                    ?: return@runCatching null
                OkHttpClient.Builder()
                    .connectTimeout(8, TimeUnit.SECONDS)
                    .readTimeout(10, TimeUnit.SECONDS)
                    .build()
                    .newCall(Request.Builder().url(url).build()).execute().use { resp ->
                        if (!resp.isSuccessful) return@use null
                        JSONObject(resp.body?.string().orEmpty()).optString("imdb_id").ifBlank { null }
                    }
            }.getOrNull()
        }

    private suspend fun enrichWithTmdb(
        items: List<MediaItemEntity>,
        apiKey: String,
        onProgress: (String) -> Unit
    ) {
        // Unique titles only - one TMDB lookup per show/movie.
        val seasonCache = mutableMapOf<String, com.flametv.data.network.TmdbSeason>()
        // Skip already-enriched items so periodic auto-sync stays cheap
        // (no TMDB calls for artwork we already have).
        items.filter { !it.isTv && it.tmdbId == null }.forEach { item ->
            try {
                val hit = TmdbClient.api.searchMovies(apiKey, item.title, item.year)
                    .results.firstOrNull()
                    ?: TmdbClient.api.searchTv(apiKey, item.title).results.firstOrNull()
                    ?: return@forEach
                dao.getByUrl(item.url)?.let { cur ->
                    dao.update(
                        cur.copy(
                            tmdbId = hit.id,
                            title = hit.displayTitle.ifBlank { cur.title },
                            overview = hit.overview,
                            posterUrl = hit.posterUrl(),
                            backdropUrl = hit.backdropUrl(),
                            rating = hit.voteAverage
                        )
                    )
                }
            } catch (_: Exception) { /* offline / bad key: keep parsed metadata */ }
        }

        items.filter { it.isTv }.groupBy { it.title.lowercase() }
            .filter { (_, eps) -> eps.any { it.tmdbId == null } }
            .forEach { (_, eps) ->
            val first = eps.first()
            try {
                val hit = TmdbClient.api.searchTv(apiKey, first.title).results.firstOrNull()
                    ?: return@forEach
                eps.forEach { ep ->
                    val season = ep.season ?: 1
                    val tmdbSeason = seasonCache.getOrPut("${hit.id}:$season") {
                        try { TmdbClient.api.getSeason(apiKey, hit.id, season) }
                        catch (_: Exception) { com.flametv.data.network.TmdbSeason() }
                    }
                    val tmdbEp = tmdbSeason.episodes.firstOrNull { it.episodeNumber == ep.episode }
                    dao.getByUrl(ep.url)?.let { cur ->
                        dao.update(
                            cur.copy(
                                tmdbId = hit.id,
                                title = hit.displayTitle.ifBlank { cur.title },
                                overview = hit.overview,
                                posterUrl = hit.posterUrl(),
                                backdropUrl = hit.backdropUrl(),
                                rating = hit.voteAverage,
                                episodeTitle = tmdbEp?.name ?: "",
                                episodeOverview = tmdbEp?.overview ?: "",
                                episodeStillUrl = tmdbEp?.stillUrl() ?: ""
                            )
                        )
                    }
                }
            } catch (_: Exception) { /* keep parsed metadata */ }
            onProgress("Matched artwork for “${first.title}”…")
        }
    }
}
