package com.flametv.ui

import android.app.Application
import android.content.Context
import android.net.wifi.p2p.WifiP2pDevice
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.flametv.automation.DeviceRole
import com.flametv.automation.DownloadRequest
import com.flametv.automation.DownloadRequests
import com.flametv.automation.EnqueueResult
import com.flametv.data.database.FlameDatabase
import com.flametv.data.database.MediaItemEntity
import com.flametv.data.network.TmdbClient
import com.flametv.data.network.ExternalCatalog
import com.flametv.data.network.PrivateHosts
import com.flametv.data.network.StreamClient
import com.flametv.data.network.TitleStreamCrawler
import com.flametv.ui.settings.AIStatus
import com.flametv.ui.settings.fromJson
import com.flametv.data.parser.TorrentFilenameParser
import com.flametv.data.network.StreamClient.ResolvedCandidate
import com.flametv.data.network.StreamStatus
import com.flametv.data.repository.PlayerSettings
import com.flametv.data.repository.PlayerSettingsRepository
import com.flametv.player.StreamCandidate
import com.flametv.player.StreamCandidateProber
import com.flametv.player.StreamCandidateRanker
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.flametv.player.StreamResolver
import com.flametv.data.network.TmdbItem
import com.flametv.data.network.TorBoxClient
import com.flametv.data.repository.MediaRepository
import com.flametv.data.repository.PreferencesRepository
import com.flametv.data.repository.ServerSettings
import com.flametv.data.repository.TorboxPositionStore
import com.flametv.server.DirectLink
import com.flametv.server.DirectState
import com.flametv.server.FlameServer
import com.flametv.server.MediaServerService
import com.flametv.server.ServerAuth
import com.flametv.server.ServiceDiscovery
import com.flametv.update.ReleaseInfo
import com.flametv.update.UpdateChecker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

sealed class TorBoxAuthState {
    object Idle : TorBoxAuthState()
    object Starting : TorBoxAuthState()
    data class WaitingForUser(
        val userCode: String,
        val deviceCode: String,
        val verificationUrl: String
    ) : TorBoxAuthState()
    data class Authenticated(val token: String) : TorBoxAuthState()
    data class Error(val message: String) : TorBoxAuthState()
}

private const val AI_SYNC_BANNER_MS = 4_000L

class LibraryViewModel(application: Application) : AndroidViewModel(application) {
    /** Known mislabeled TorBox torrents: lowercase filename substring -> corrected title. */
    private val TORBOX_TITLE_CORRECTIONS = mapOf(
        "avengers.doomsday" to "Doomsday Avengers (The Asylum)",
        "avengers doomsday" to "Doomsday Avengers (The Asylum)",
    )
    private val appContext = application.applicationContext

    private val database = FlameDatabase.get(application)
    private val repository = MediaRepository(database.mediaItemDao())
    private val preferences = PreferencesRepository(application)
    private val playerPreferences = PlayerSettingsRepository(application)

    val playerSettings: StateFlow<PlayerSettings> = playerPreferences.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PlayerSettings())

    val settings: StateFlow<ServerSettings> = preferences.settings
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), ServerSettings())

    val allItems: StateFlow<List<MediaItemEntity>> = repository.observeAll()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // In-memory TorBox cloud item being played (not stored in Room).
    private val _torboxPlaybackItem = MutableStateFlow<MediaItemEntity?>(null)
    val torboxPlaybackItem: StateFlow<MediaItemEntity?> = _torboxPlaybackItem

    fun setTorboxPlayback(item: MediaItemEntity) { _torboxPlaybackItem.value = item }
    fun clearTorboxPlayback() { _torboxPlaybackItem.value = null }

    // TorBox cloud items fetched on demand (not stored in Room).
    private val _torboxItems = MutableStateFlow<List<TorBoxClient.TorBoxItem>>(emptyList())
    val torboxItems: StateFlow<List<TorBoxClient.TorBoxItem>> = _torboxItems

    private var torboxEnrichJob: Job? = null

    private val _avSyncStatus = MutableStateFlow("")
    val avSyncStatus: StateFlow<String> = _avSyncStatus

    /** Ask the host's AI + ffprobe for an A/V sync offset, then store it in
     *  PlayerSettings so both ExoPlayer and VLC apply it on the next prepare.
     *  Runs off the main thread and never blocks playback startup. */
    fun applyAiAvSync(name: String, url: String) {
        if (name.isBlank() && url.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            val base = preferences.settings.first().serverUrl.trimEnd('/')
            if (base.isBlank()) return@launch
            try {
                val qName = java.net.URLEncoder.encode(name, "UTF-8")
                val qUrl = java.net.URLEncoder.encode(url, "UTF-8")
                val conn = java.net.URL("$base/api/ai/sync?name=$qName&url=$qUrl").openConnection()
                    as java.net.HttpURLConnection
                conn.connectTimeout = 3000
                conn.readTimeout = 9000
                val body = conn.inputStream.bufferedReader().readText()
                conn.disconnect()
                val json = JSONObject(body)
                val offset = json.optLong("offset_ms", 0L).coerceIn(-5000L, 5000L)
                val source = json.optString("source", "none")
                if (offset != 0L) {
                    playerPreferences.update { s -> s.copy(audioDelayMs = offset) }
                    val msg = "AI A/V sync ($source): ${if (offset > 0) "+" else ""}$offset ms"
                    _avSyncStatus.value = msg
                    // Auto-dismiss the transient banner so it doesn't linger on screen.
                    // Only clear if it's still this same message (not superseded by a newer sync).
                    viewModelScope.launch {
                        delay(AI_SYNC_BANNER_MS)
                        if (_avSyncStatus.value == msg) _avSyncStatus.value = ""
                    }
                } else {
                    _avSyncStatus.value = ""
                }
            } catch (e: Exception) {
                _avSyncStatus.value = ""
            }
        }
    }

    private fun cleanAiTitle(base: String, name: String): String {
        if (base.isBlank()) return ""
        val encoded = java.net.URLEncoder.encode(name, "UTF-8")
        val conn = java.net.URL("$base/api/ai/title?name=$encoded").openConnection()
            as java.net.HttpURLConnection
        conn.connectTimeout = 4000
        conn.readTimeout = 12000
        val body = conn.inputStream.bufferedReader().readText()
        conn.disconnect()
        return runCatching { org.json.JSONObject(body).optString("title", "").trim() }
            .getOrDefault("")
    }

    /** Fetch TorBox cloud library items, expand multi-episode season packs into
     *  individual episode cards, then auto-clean titles with AI and attach
     *  TMDB posters in the background (no APK reinstall needed). */
    fun loadTorboxItems() {
        viewModelScope.launch(Dispatchers.IO) {
            var settings = preferences.settings.first()
            val hostBase = settings.serverUrl.trimEnd('/')
            // Prefer the FlameTV host: it has the valid key and outbound
            // internet, so TV/phone on the direct hotspot always see cloud
            // titles even if their own internet/DNS path is unavailable.
            val (hostItems, hostKey) = TorBoxClient.getLibraryFromHost(hostBase)
            var raw = hostItems
            var effectiveKey = hostKey.ifBlank {
                settings.torboxApiKey.ifBlank { com.flametv.BuildConfig.TORBOX_API_KEY }
            }
            if (hostKey.isNotBlank() && hostKey != settings.torboxApiKey) {
                preferences.save(settings.copy(torboxApiKey = hostKey), mirrorForHosting = false)
                settings = preferences.settings.first()
            }
            if (raw.isEmpty()) {
                // Direct fallback (also works when the Debian host is off).
                effectiveKey = settings.torboxApiKey.ifBlank { com.flametv.BuildConfig.TORBOX_API_KEY }
                if (effectiveKey.isBlank()) {
                    _torboxItems.value = emptyList()
                    return@launch
                }
                raw = TorBoxClient.getLibrary(effectiveKey)
                val baked = com.flametv.BuildConfig.TORBOX_API_KEY.trim()
                if (raw.isEmpty() && baked.isNotBlank() && baked != effectiveKey) {
                    raw = TorBoxClient.getLibrary(baked)
                    if (raw.isNotEmpty()) {
                        effectiveKey = baked
                        preferences.save(settings.copy(torboxApiKey = baked), mirrorForHosting = false)
                        settings = preferences.settings.first()
                    }
                }
            }
            // Season packs contain one video file per episode; expose each
            // episode as its own playable card instead of a single season blob.
            val episodeRegex = Regex("""S\d{1,2}E\d{1,2}""", RegexOption.IGNORE_CASE)
            val expanded = mutableListOf<TorBoxClient.TorBoxItem>()
            for (tb in raw) {
                val videoFiles = tb.files.filter { episodeRegex.containsMatchIn(it.name) }
                if (videoFiles.size > 1) {
                    for (f in videoFiles) {
                        val epName = f.name.substringAfterLast('/')
                        expanded.add(tb.copy(
                            name = epName,
                            files = listOf(f),
                            displayTitle = "",
                            posterPath = tb.posterPath,
                            cardId = 0
                        ))
                    }
                } else {
                    expanded.add(tb.copy(cardId = 0))
                }
            }
            val entries = expanded.mapIndexed { idx, tb -> tb.copy(cardId = idx + 1) }
            _torboxItems.value = entries
            if (entries.isEmpty()) return@launch
            torboxEnrichJob?.cancel()
            torboxEnrichJob = viewModelScope.launch(Dispatchers.IO) {
                val tmdbKey = settings.tmdbApiKey.ifBlank { com.flametv.BuildConfig.TMDB_API_KEY }
                val base = settings.serverUrl.trimEnd('/')
                val posterCache = mutableMapOf<String, String?>()
                var aiCalls = 0
                val enriched = entries.map { tb ->
                    val parsed = TorrentFilenameParser.parse(tb.name)
                    var showTitle = parsed.title.ifBlank { tb.name }
                     // Known mislabeled TorBox torrents: lowercase filename substring -> corrected title
                     val correction = TORBOX_TITLE_CORRECTIONS.entries.firstOrNull { (k, _) ->
                         tb.name.lowercase().contains(k)
                     }?.value
                     if (correction != null) showTitle = correction
                    val looksMessy = showTitle.contains('.') || showTitle.contains('_') ||
                        showTitle.contains('[') || showTitle.length > 60
                    if (looksMessy && base.isNotBlank() && aiCalls < 15) {
                        aiCalls++
                        val aiTitle = runCatching { cleanAiTitle(base, tb.name) }.getOrDefault("")
                        if (aiTitle.isNotBlank()) showTitle = aiTitle
                    }
                    val label = if (parsed.season != null && parsed.episode != null)
                        "$showTitle - S%02dE%02d".format(parsed.season, parsed.episode)
                    else showTitle
                    val poster = if (tmdbKey.isNotBlank())
                        posterCache.getOrPut(showTitle.lowercase()) {
                            runCatching { TorBoxClient.tmdbPosterPath(tmdbKey, showTitle) }
                                .getOrNull()
                        }
                    else null
                    tb.copy(displayTitle = label, showTitle = showTitle, posterPath = poster)
                }
                _torboxItems.value = enriched
            }
        }
    }

    /** Returns true if any TorBox cloud item matches the given title (case-insensitive, partial match). */
    fun isTorboxAvailable(title: String): Boolean {
        if (title.isBlank()) return false
        val t = title.lowercase()
        return _torboxItems.value.any { item ->
            item.name.lowercase().contains(t) || t.contains(item.name.lowercase().take(20))
        }
    }

    val continueWatching: StateFlow<List<MediaItemEntity>> = repository.observeContinueWatching()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val recentlyAdded: StateFlow<List<MediaItemEntity>> = repository.observeRecentlyAdded()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val movies: StateFlow<List<MediaItemEntity>> = repository.observeMovies()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val episodes: StateFlow<List<MediaItemEntity>> = repository.observeEpisodes()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _syncStatus = MutableStateFlow("Not synced yet.")
    val syncStatus: StateFlow<String> = _syncStatus
    private val _isSyncing = MutableStateFlow(false)
    val isSyncing: StateFlow<Boolean> = _isSyncing

    // ---- TMDB Discover + phone-side download request queue ----------------
    private val _discoverRows = MutableStateFlow<List<DiscoverRow>>(emptyList())
    val discoverRows: StateFlow<List<DiscoverRow>> = _discoverRows

    private val _addonSources = MutableStateFlow<List<AddonSource>>(emptyList())
    val addonSources: StateFlow<List<AddonSource>> = _addonSources

    // TorBox device-code auth state
    private val _torboxAuthState = MutableStateFlow<TorBoxAuthState>(TorBoxAuthState.Idle)
    val torboxAuthState: StateFlow<TorBoxAuthState> = _torboxAuthState
    private var torboxPollJob: Job? = null

    private val _discoverSearchResults = MutableStateFlow<List<TmdbItem>>(emptyList())
    val discoverSearchResults: StateFlow<List<TmdbItem>> = _discoverSearchResults

    private val _discoverStatus = MutableStateFlow("")
    val discoverStatus: StateFlow<String> = _discoverStatus

    private val _discoverLoading = MutableStateFlow(false)
    val discoverLoading: StateFlow<Boolean> = _discoverLoading

    private val _requestedKeys = MutableStateFlow<Set<String>>(emptySet())
    val requestedKeys: StateFlow<Set<String>> = _requestedKeys

    private val _requestStates = MutableStateFlow<Map<String, String>>(emptyMap())
    val requestStates: StateFlow<Map<String, String>> = _requestStates

    private val _requestMessage = MutableStateFlow("")
    val requestMessage: StateFlow<String> = _requestMessage

    // ---- Play now (stream & auto-evict) ----------------------------------
    private val _streamStatus = MutableStateFlow<StreamStatus?>(null)
    val streamStatus: StateFlow<StreamStatus?> = _streamStatus

    private val _streamPlayback = MutableStateFlow<StreamPlayback?>(null)
    val streamPlayback: StateFlow<StreamPlayback?> = _streamPlayback

    private val _streamMessage = MutableStateFlow("")
    val streamMessage: StateFlow<String> = _streamMessage

    // Stream candidate picker: null = hidden, empty+!loading = nothing found.
    private val _streamCandidates = MutableStateFlow<List<com.flametv.data.network.StreamCandidate>?>(null)
    val streamCandidates: StateFlow<List<com.flametv.data.network.StreamCandidate>?> = _streamCandidates

    private val _streamCandidatesLoading = MutableStateFlow(false)
    val streamCandidatesLoading: StateFlow<Boolean> = _streamCandidatesLoading

    // AI provider status (Kilo Gateway / local-only fallback)
    private val _aiStatus = MutableStateFlow(com.flametv.ui.settings.AIStatus())
    val aiStatus: StateFlow<com.flametv.ui.settings.AIStatus> = _aiStatus

    private var streamJob: Job? = null
    private var candidateJob: Job? = null
    private var playbackResolveJob: Job? = null
    private var librarySourcesJob: Job? = null
    private var libraryPlaybackItem: MediaItemEntity? = null
    private var libraryResolvedSubtitles: List<Map<String, String>> = emptyList()

    private data class PlaybackMeta(
        val title: String,
        val tmdbId: Int,
        val mediaType: String,
        val year: Int?,
        val season: Int?,
        val episode: Int?
    )
    private var playbackMeta: PlaybackMeta? = null

    /** Last base that successfully resolved a title via /api/resolve; tried
     *  first on the next resolve to avoid walking all bases every time. */
    private var lastSuccessfulBase: String = ""

    /** Client-side crawler that searches public torrent indexers for more
     *  streams per title, in addition to the host's /api/resolve. */
    private val titleStreamCrawler = TitleStreamCrawler()

    // Playback sources from /api/resolve (or the local library): ordered
    // list + current index. Playback starts at 0 and auto-advances when a
    // torrent is dead (no data / player error); the PlayerScreen "Sources"
    // dropdown lets the user pick any of them.
    private var internetStreamCandidates: List<StreamCandidate> = emptyList()
    private var streamCurrentIndex = 0
    private val triedStreamCandidates = mutableSetOf<String>()

    private fun candidateKey(c: StreamCandidate): String = when {
        !c.url.isNullOrBlank() -> "url:${c.url}"
        !c.magnet.isNullOrBlank() -> "magnet:${c.magnet}"
        else -> "label:${c.label}"
    }

    @Synchronized
    private fun markCandidateTried(c: StreamCandidate) {
        triedStreamCandidates.add(candidateKey(c))
    }

    @Synchronized
    private fun clearTriedCandidates() {
        triedStreamCandidates.clear()
    }

    /** Next candidate not yet attempted (forward in ranked order, then wrap),
     *  or -1 when every candidate has been tried. Prevents fallback loops. */
    @Synchronized
    private fun nextUntriedCandidateIndex(): Int {
        if (internetStreamCandidates.size <= 1) return -1
        val current = streamCurrentIndex.coerceIn(0, internetStreamCandidates.lastIndex)
        for (offset in 1..internetStreamCandidates.size) {
            val idx = (current + offset) % internetStreamCandidates.size
            if (candidateKey(internetStreamCandidates[idx]) !in triedStreamCandidates) {
                return idx
            }
        }
        return -1
    }

    // Active source for the library player route (player/{itemId}) so that
    // switching between the local library file and /api/resolve addon
    // alternatives reuses the same player pipeline without touching the
    // transient Play-now streamPlayback used by the "stream" route.
    private val _activePlaybackSource = MutableStateFlow<ActivePlaybackSource?>(null)
    val activePlaybackSource: StateFlow<ActivePlaybackSource?> = _activePlaybackSource

    data class StreamSourceOption(
        val index: Int,
        val label: String,
        val current: Boolean,
        val candidate: StreamCandidate? = null,
        val badge: String = ""
    )

    private val _streamSourceOptions = MutableStateFlow<List<StreamSourceOption>>(emptyList())
    val streamSourceOptions: StateFlow<List<StreamSourceOption>> = _streamSourceOptions

    private fun refreshStreamSourceOptions() {
        internetStreamCandidates.getOrNull(streamCurrentIndex)?.let(::markCandidateTried)
        _streamSourceOptions.value = internetStreamCandidates.mapIndexed { i, c ->
            StreamSourceOption(
                index = i,
                label = c.label.ifBlank { "Source ${i + 1}" },
                current = i == streamCurrentIndex,
                candidate = c,
                badge = c.badgeText
            )
        }
    }

    /** Convert one /api/resolve candidate to the unified playback candidate.
     *  Non-English single-language candidates are dropped (blocked) unless the
     *  quality text advertises multiple audio tracks. */
    private fun resolvedToStreamCandidate(c: ResolvedCandidate): StreamCandidate? {
        val label = describeStreamCandidate(c)
        val lang = parseCandidateLanguage(c.quality)
        // Block non-English single-language streams; "multi" is kept so the
        // player can expose its audio track picker.
        if (lang != "" && lang != "en" && lang != "multi") return null
        val base = when {
            c.url.isNotBlank() -> StreamCandidate(
                label = label,
                kind = StreamCandidate.Kind.HOST_PLAY,
                url = c.url,
                magnet = c.magnet.ifBlank { null },
                headers = c.headers,
                language = lang
            )
            c.magnet.isNotBlank() -> StreamCandidate(
                label = label,
                kind = StreamCandidate.Kind.LOCAL_TORRSERVER,
                magnet = c.magnet,
                headers = c.headers,
                language = lang
            )
            else -> return null
        }
        val hintText = listOf(
            c.quality, c.provider,
            c.url.substringAfterLast('/').substringBefore('?')
        ).joinToString(" ")
        return StreamCandidateRanker.enrich(base, hintText)
    }

    /** Parallel short HEAD probe + smart ranking for direct candidates. */
    private suspend fun rankCandidates(
        candidates: List<StreamCandidate>,
        settings: ServerSettings
    ): List<StreamCandidate> {
        if (candidates.size <= 1) return StreamCandidateRanker.deduplicate(candidates)
        val prefs = playerPreferences.settings.first()
        val quality = when (prefs.preferredQuality) {
            "4K" -> StreamCandidateRanker.PreferredQuality.P4K
            "1080p" -> StreamCandidateRanker.PreferredQuality.P1080
            "720p" -> StreamCandidateRanker.PreferredQuality.P720
            else -> StreamCandidateRanker.PreferredQuality.AUTO
        }
        val auth = if (settings.username.isNotBlank()) {
            val url = runCatching { settings.serverUrl.toHttpUrlOrNull() }.getOrNull()
            if (url != null && PrivateHosts.credentialsAllowed(url)) {
                "Authorization" to Credentials.basic(settings.username, settings.password)
            } else null
        } else null
        val reachable = StreamCandidateProber.probe(candidates, auth)
        val probed = candidates.any { !it.url.isNullOrBlank() }
        return StreamCandidateRanker.rank(
            candidates,
            StreamCandidateRanker.RankContext(
                preferredQuality = quality,
                reachableUrls = reachable,
                probed = probed,
                preferLocalLibrary = prefs.preferLocalLibrary
            )
        )
    }

    /** Heuristic language parse from a candidate's quality/title text. */
    private fun parseCandidateLanguage(text: String): String {
        val t = text.lowercase()
        val multi = t.contains("multi") || t.contains("dual") ||
            t.contains("ita eng") || t.contains("eng ita") ||
            t.contains("eng rus") || t.contains("rus eng")
        val hasEng = t.contains("eng") || t.contains("english")
        val nonEng = listOf("ita", "rus", "cs", "cz", "spa", "por", "fra",
            "deu", "jpn", "kor", "chn", "pol", "tur", "ara", "hin", "tam",
            "tel")
        val hasNonEng = nonEng.any { n ->
            Regex("\\b$n\\b").containsMatchIn(t)
        }
        val cyrillic = t.contains(Regex("[а-яё]"))
        return when {
            multi -> "multi"
            hasEng && !hasNonEng -> "en"
            hasNonEng || cyrillic -> "non-en"
            else -> ""
        }
    }

    private fun describeStreamCandidate(c: ResolvedCandidate): String {
        val titleLine = c.quality.substringBefore('\n').trim()
        val seeders = Regex("👤\\s*(\\d+)").find(c.quality)?.groupValues?.get(1)
        return buildString {
            append(c.provider.ifBlank { "Source" })
            if (titleLine.isNotBlank() && titleLine != c.provider) {
                append(" · ").append(titleLine)
            }
            if (seeders != null) append(" · 👤 ").append(seeders)
        }
    }

    private fun resetStreamFallbacks() {
        playbackResolveJob?.cancel()
        playbackResolveJob = null
        librarySourcesJob?.cancel()
        librarySourcesJob = null
        internetStreamCandidates = emptyList()
        streamCurrentIndex = 0
        clearTriedCandidates()
        libraryPlaybackItem = null
        libraryResolvedSubtitles = emptyList()
        _activePlaybackSource.value = null
        _streamSourceOptions.value = emptyList()
    }

    private fun stopStreamSessionAsync(id: String) {
        if (id.isBlank()) return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { StreamClient.stop(preferences.settings.first(), id) }
        }
    }

    private fun applyStreamCandidate(c: StreamCandidate) {
        val current = _streamPlayback.value ?: return
        val url = c.url?.takeIf { it.isNotBlank() } ?: return
        if (current.sessionId.isNotBlank()) stopStreamSessionAsync(current.sessionId)
        _streamPlayback.value = current.copy(
            sessionId = "",
            url = url,
            fileName = url.substringAfterLast('/').substringBefore('?'),
            headers = c.headers,
            mime = c.mime,
            sourceLabel = "Internet stream · " + c.label.ifBlank { "alternate" }
        )
        refreshStreamSourceOptions()
    }

    private fun applyResolvedCandidate(c: StreamCandidate, playable: StreamResolver.Resolved) {
        val current = _streamPlayback.value ?: return
        if (current.sessionId.isNotBlank() && current.sessionId != playable.sessionId) {
            stopStreamSessionAsync(current.sessionId)
        }
        _streamPlayback.value = current.copy(
            sessionId = playable.sessionId,
            url = playable.url,
            fileName = playable.fileName.ifBlank {
                playable.url.substringAfterLast('/').substringBefore('?')
            },
            headers = playable.headers,
            mime = playable.mime ?: c.mime,
            sourceLabel = "Internet stream · " + c.label.ifBlank { "source" }
        )
        refreshStreamSourceOptions()
    }

    /** Resolve one candidate (lazily contacting TorrServer for LOCAL_TORRSERVER). */
    suspend fun resolvePlaybackCandidate(
        candidate: StreamCandidate,
        onStatus: ((StreamStatus) -> Unit)? = null
    ): StreamResolver.Resolved {
        val meta = playbackMeta
        val current = _streamPlayback.value
        return StreamResolver.resolve(
            settings = preferences.settings.first(),
            candidate = candidate,
            title = meta?.title ?: current?.title ?: "",
            tmdbId = meta?.tmdbId ?: current?.tmdbId ?: 0,
            mediaType = meta?.mediaType ?: current?.mediaType ?: "movie",
            year = meta?.year,
            season = meta?.season,
            episode = meta?.episode,
            onStatus = { status -> onStatus?.invoke(status) }
        )
    }

    private fun launchPlaybackResolution(candidate: StreamCandidate, title: String) {
        playbackResolveJob?.cancel()
        playbackResolveJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                _streamStatus.value = StreamStatus(
                    title = title,
                    state = "starting",
                    detail = "Connecting to TorrServer…"
                )
                val playable = resolvePlaybackCandidate(candidate) { status ->
                    _streamStatus.value = status
                }
                _streamStatus.value = null
                applyResolvedCandidate(candidate, playable)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (_streamPlayback.value == null) {
                    _streamStatus.value = null
                    return@launch
                }
                handleResolveFailure("Could not play source: ${e.message}")
            }
        }
    }

    private fun applyLibraryCandidate(c: StreamCandidate) {
        val url = c.url?.takeIf { it.isNotBlank() } ?: return
        val previous = _activePlaybackSource.value
        if (previous?.sessionId?.isNotBlank() == true) {
            stopStreamSessionAsync(previous.sessionId)
        }
        _activePlaybackSource.value = ActivePlaybackSource(
            url = url,
            fileName = url.substringAfterLast('/').substringBefore('?'),
            headers = c.headers,
            mime = c.mime ?: TorrentFilenameParser.mimeTypeForFile(url),
            subtitles = libraryResolvedSubtitles,
            sourceLabel = c.label.ifBlank { "Source" },
            kind = c.kind
        )
        refreshStreamSourceOptions()
    }

    private fun launchLibraryPlaybackResolution(candidate: StreamCandidate, item: MediaItemEntity) {
        playbackResolveJob?.cancel()
        playbackResolveJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                _streamStatus.value = StreamStatus(
                    title = item.title,
                    state = "starting",
                    detail = "Connecting to TorrServer…"
                )
                val playable = StreamResolver.resolve(
                    settings = preferences.settings.first(),
                    candidate = candidate,
                    title = item.title.ifBlank { item.fileName.substringBeforeLast('.') },
                    tmdbId = item.tmdbId ?: 0,
                    mediaType = if (item.isTv) "tv" else "movie",
                    year = item.year,
                    season = item.season,
                    episode = item.episode,
                    onStatus = { status -> _streamStatus.value = status }
                )
                _streamStatus.value = null
                if (libraryPlaybackItem?.id != item.id) {
                    stopStreamSessionAsync(playable.sessionId)
                    return@launch
                }
                val previous = _activePlaybackSource.value
                if (previous?.sessionId?.isNotBlank() == true &&
                    previous.sessionId != playable.sessionId
                ) {
                    stopStreamSessionAsync(previous.sessionId)
                }
                _activePlaybackSource.value = ActivePlaybackSource(
                    url = playable.url,
                    fileName = playable.fileName.ifBlank {
                        playable.url.substringAfterLast('/').substringBefore('?')
                    },
                    headers = playable.headers,
                    mime = playable.mime ?: candidate.mime,
                    subtitles = libraryResolvedSubtitles,
                    sourceLabel = candidate.label.ifBlank { "Source" },
                    kind = candidate.kind,
                    sessionId = playable.sessionId
                )
                refreshStreamSourceOptions()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (libraryPlaybackItem?.id != item.id) {
                    _streamStatus.value = null
                    return@launch
                }
                handleResolveFailure("Could not play source: ${e.message}")
            }
        }
    }

    private fun handleResolveFailure(message: String) {
        _streamStatus.value = null
        if (nextUntriedCandidateIndex() >= 0) {
            viewModelScope.launch { advanceStreamCandidate() }
        } else {
            _streamMessage.value = message
        }
    }

    /**
     * Prepare the candidate list for a library file played through the
     * player/{itemId} route: the saved library file is always candidate 0;
     * /api/resolve addon streams are appended asynchronously as alternatives.
     */
    fun loadLibrarySources(item: MediaItemEntity) {
        if (item.url.isBlank()) return
        if (libraryPlaybackItem?.id == item.id && internetStreamCandidates.isNotEmpty()) return
        _streamMessage.value = ""
        resetStreamFallbacks()
        libraryPlaybackItem = item
        libraryResolvedSubtitles = item.subtitleUrl?.takeIf { it.isNotBlank() }
            ?.let { listOf(mapOf("url" to it, "label" to "Sidecar subtitle")) }
            ?: emptyList()
        val mime = TorrentFilenameParser.mimeTypeForFile(item.fileName.ifBlank { item.url })
        val base = StreamCandidate(
            label = "Library file · " + item.fileName.ifBlank { item.title },
            kind = StreamCandidate.Kind.LIBRARY,
            url = item.url,
            mime = mime
        )
        internetStreamCandidates = listOf(base)
        streamCurrentIndex = 0
        refreshStreamSourceOptions()
        _activePlaybackSource.value = ActivePlaybackSource(
            url = item.url,
            fileName = item.fileName.ifBlank { item.url.substringAfterLast('/') },
            mime = mime,
            subtitles = libraryResolvedSubtitles,
            sourceLabel = "Library file · saved on phone",
            kind = StreamCandidate.Kind.LIBRARY
        )
        librarySourcesJob?.cancel()
        librarySourcesJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val settings = preferences.settings.first()
                val title = item.title.ifBlank { item.fileName.substringBeforeLast('.') }
                if (title.isBlank()) return@launch
                val resolved = StreamClient.resolveExternal(
                    settings = settings,
                    title = title,
                    tmdbId = item.tmdbId ?: 0,
                    mediaType = if (item.isTv) "tv" else "movie",
                    year = item.year,
                    season = item.season,
                    episode = item.episode,
                    timeoutSec = 15
                )
                if (libraryPlaybackItem?.id != item.id) return@launch
                val alternatives = resolved.candidates
                    .mapNotNull(::resolvedToStreamCandidate)
                    .filter {
                        it.kind == StreamCandidate.Kind.HOST_PLAY ||
                            it.kind == StreamCandidate.Kind.LOCAL_TORRSERVER
                    }
                if (alternatives.isEmpty()) return@launch
                val merged = (internetStreamCandidates + alternatives).distinctBy { c ->
                    c.url?.takeIf { it.isNotBlank() }?.let { "url:$it" }
                        ?: c.magnet?.takeIf { it.isNotBlank() }?.let { "magnet:$it" }
                        ?: "label:${c.label}"
                }
                if (libraryPlaybackItem?.id == item.id) {
                    val seenSubs = mutableSetOf<String>()
                    libraryResolvedSubtitles = (libraryResolvedSubtitles + resolved.subtitles)
                        .filter { sub ->
                            val key = (sub["url"] ?: sub["src"] ?: sub["file"] ?: sub["href"])
                                ?.takeIf { it.isNotBlank() } ?: sub.toString()
                            seenSubs.add(key)
                        }
                    _activePlaybackSource.value = _activePlaybackSource.value?.copy(
                        subtitles = libraryResolvedSubtitles
                    )
                    internetStreamCandidates = rankCandidates(merged, settings)
                    refreshStreamSourceOptions()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // No addon alternatives is normal for a local library item.
            }
        }
    }

    /** Leaving the library player: drop candidates + any resolved session. */
    fun endLibraryPlayback() {
        if (libraryPlaybackItem == null) return
        librarySourcesJob?.cancel()
        librarySourcesJob = null
        playbackResolveJob?.cancel()
        playbackResolveJob = null
        val sessionId = _activePlaybackSource.value?.sessionId.orEmpty()
        libraryPlaybackItem = null
        libraryResolvedSubtitles = emptyList()
        _activePlaybackSource.value = null
        internetStreamCandidates = emptyList()
        streamCurrentIndex = 0
        _streamSourceOptions.value = emptyList()
        if (sessionId.isNotBlank()) stopStreamSessionAsync(sessionId)
    }

    // ---- Full-catalog Discover pagination --------------------------------
    private val _discoverMoreAvailable = MutableStateFlow(false)
    val discoverMoreAvailable: StateFlow<Boolean> = _discoverMoreAvailable

    // ---- Per-episode browsing for a Discover TV title ----------------------
    private val _discoverTvSeasons = MutableStateFlow<List<com.flametv.data.network.TmdbSeason>>(emptyList())
    val discoverTvSeasons: StateFlow<List<com.flametv.data.network.TmdbSeason>> = _discoverTvSeasons
    private val _discoverTvEpisodes = MutableStateFlow<List<com.flametv.data.network.TmdbEpisode>>(emptyList())
    val discoverTvEpisodes: StateFlow<List<com.flametv.data.network.TmdbEpisode>> = _discoverTvEpisodes
    private val _discoverTvEpisodesLoading = MutableStateFlow(false)
    val discoverTvEpisodesLoading: StateFlow<Boolean> = _discoverTvEpisodesLoading
    private var discoverTvEpisodesJob: Job? = null

    fun loadDiscoverTvSeasons(item: com.flametv.data.network.TmdbItem) {
        if (item.id == 0) return
        discoverTvEpisodesJob?.cancel()
        discoverTvEpisodesJob = viewModelScope.launch(Dispatchers.IO) {
            val key = tmdbApiKey()
            if (key.isBlank()) {
                _discoverTvSeasons.value = emptyList()
                _discoverTvEpisodes.value = emptyList()
                return@launch
            }
            val tmdbId = resolveTmdbTvIdForDiscover(key, item)
            val seasons = if (tmdbId <= 0) emptyList() else
                runCatching { TmdbClient.api.getTv(key, tmdbId).seasons }
                    .getOrNull()
                    .orEmpty()
                    .filter { it.seasonNumber > 0 }
                    .sortedBy { it.seasonNumber }
            _discoverTvSeasons.value = seasons
            val first = seasons.firstOrNull()
            if (first != null) loadDiscoverTvEpisodesResolved(tmdbId, first.seasonNumber)
        }
    }

    private fun loadDiscoverTvEpisodesResolved(tmdbId: Int, seasonNumber: Int) {
        discoverTvEpisodesJob?.cancel()
        discoverTvEpisodesJob = viewModelScope.launch(Dispatchers.IO) {
            _discoverTvEpisodesLoading.value = true
            val key = tmdbApiKey()
            val episodes = if (key.isBlank() || tmdbId <= 0) emptyList() else
                runCatching { TmdbClient.api.getSeason(key, tmdbId, seasonNumber).episodes }
                    .getOrNull().orEmpty()
            _discoverTvEpisodes.value = episodes
            _discoverTvEpisodesLoading.value = false
        }
    }

    fun loadDiscoverTvEpisodes(item: com.flametv.data.network.TmdbItem, seasonNumber: Int) {
        discoverTvEpisodesJob?.cancel()
        discoverTvEpisodesJob = viewModelScope.launch(Dispatchers.IO) {
            _discoverTvEpisodesLoading.value = true
            val key = tmdbApiKey()
            val tmdbId = resolveTmdbTvIdForDiscover(key, item)
            val episodes = if (key.isBlank() || tmdbId <= 0) emptyList() else
                runCatching { TmdbClient.api.getSeason(key, tmdbId, seasonNumber).episodes }
                    .getOrNull().orEmpty()
            _discoverTvEpisodes.value = episodes
            _discoverTvEpisodesLoading.value = false
        }
    }

    /** Loads every episode across ALL seasons of a TV show into
     *  [_discoverTvEpisodes] so the Discover detail page can list all
     *  episodes at once instead of just one season's worth. */
    fun loadDiscoverAllEpisodes(item: com.flametv.data.network.TmdbItem) {
        discoverTvEpisodesJob?.cancel()
        discoverTvEpisodesJob = viewModelScope.launch(Dispatchers.IO) {
            _discoverTvEpisodesLoading.value = true
            val key = tmdbApiKey()
            val allEpisodes = if (key.isBlank()) emptyList() else {
                // External catalog items (YTS/TVmaze/Jikan/AniList/Archive) use
                // namespaced fake IDs that TMDB doesn't know. Resolve to a real
                // TMDB TV id by title so episode lists still work.
                val tmdbId = resolveTmdbTvIdForDiscover(key, item)
                if (tmdbId <= 0) {
                    _discoverTvSeasons.value = emptyList()
                    emptyList()
                } else {
                    val seasons = runCatching { TmdbClient.api.getTv(key, tmdbId).seasons }
                        .getOrNull()
                        .orEmpty()
                        .filter { it.seasonNumber > 0 }
                        .sortedBy { it.seasonNumber }
                    // Keep the season list populated too: the detail screen hides
                    // the episode section when seasons is empty.
                    _discoverTvSeasons.value = seasons
                    seasons.flatMap { s ->
                        runCatching { TmdbClient.api.getSeason(key, tmdbId, s.seasonNumber).episodes }
                            .getOrNull().orEmpty()
                    }.sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
                }
            }
            _discoverTvEpisodes.value = allEpisodes
            _discoverTvEpisodesLoading.value = false
        }
    }

    private suspend fun resolveTmdbTvIdForDiscover(
        key: String,
        item: com.flametv.data.network.TmdbItem
    ): Int {
        // Real TMDB IDs are small; our external catalogs use >= 1_400_000_000.
        if (item.id > 0 && item.id < 1_400_000_000) return item.id
        val title = item.displayTitle.trim()
        if (title.isBlank()) return 0
        val year = item.releaseDate?.take(4)?.toIntOrNull()
            ?: item.firstAirDate?.take(4)?.toIntOrNull()
        val hits = runCatching { TmdbClient.api.searchTv(key, title).results }.getOrNull().orEmpty()
        val exact = hits.firstOrNull {
            it.name.equals(title, ignoreCase = true) && (year == null || it.firstAirDate?.startsWith(year.toString()) == true)
        }
        val byYear = exact ?: hits.firstOrNull {
            year != null && it.firstAirDate?.startsWith(year.toString()) == true
        }
        return (byYear ?: hits.firstOrNull())?.id ?: 0
    }

    // ---- All-episode list for a library show ------------------------------
    // The library details page lists every episode of the series, including
    // ones that are not in the library folder; those stream through the same
    // /api/resolve path Discover uses, so playback matches Discover.
    private val _libraryShowEpisodes =
        MutableStateFlow<List<com.flametv.data.network.TmdbEpisode>>(emptyList())
    val libraryShowEpisodes: StateFlow<List<com.flametv.data.network.TmdbEpisode>> = _libraryShowEpisodes
    private val _libraryShowEpisodesLoading = MutableStateFlow(false)
    val libraryShowEpisodesLoading: StateFlow<Boolean> = _libraryShowEpisodesLoading
    private var libraryShowEpisodesJob: Job? = null

    /** TMDB key: user override from Server Setup, else the baked-in key. */
    private suspend fun tmdbApiKey(): String {
        val user = preferences.settings.first().tmdbApiKey.trim()
        return user.ifBlank { com.flametv.BuildConfig.TMDB_API_KEY.trim() }
    }

    fun loadLibraryShowEpisodes(tmdbId: Int?, showTitle: String, episodes: List<MediaItemEntity>) {
        libraryShowEpisodesJob?.cancel()
        // Clear stale episodes whenever we (re)load for a (possibly new) show.
        _libraryShowEpisodes.value = emptyList()
        _libraryShowEpisodesLoading.value = true
        libraryShowEpisodesJob = viewModelScope.launch(Dispatchers.IO) {
            val key = tmdbApiKey()
            if (key.isBlank()) {
                _libraryShowEpisodes.value = emptyList()
                _libraryShowEpisodesLoading.value = false
                return@launch
            }
            // Resolve a usable TMDB id: prefer the anchor's, then a sibling's,
            // then a title search against TMDB.
            var resolvedId = tmdbId?.takeIf { it > 0 }
            if (resolvedId == null) {
                resolvedId = episodes.firstOrNull { (it.tmdbId ?: 0) > 0 }?.tmdbId
            }
            if (resolvedId == null) {
                val search = runCatching { TmdbClient.api.searchTv(key, showTitle) }
                    .onFailure { android.util.Log.e("FlameTV", "TMDB search/tv failed for '$showTitle'", it) }
                    .getOrNull()
                resolvedId = search?.results?.firstOrNull()?.id?.takeIf { it > 0 }
            }
            if (resolvedId == null || resolvedId <= 0) {
                android.util.Log.w("FlameTV", "No TMDB id resolved for '$showTitle'; skipping episode fetch")
                _libraryShowEpisodes.value = emptyList()
                _libraryShowEpisodesLoading.value = false
                return@launch
            }
            val tv = runCatching { TmdbClient.api.getTv(key, resolvedId) }
                .onFailure { android.util.Log.e("FlameTV", "TMDB getTv failed for id=$resolvedId", it) }
                .getOrNull()
            val seasons = tv?.seasons?.orEmpty()
                ?.filter { it.seasonNumber > 0 }
                ?.sortedBy { it.seasonNumber }
                ?: emptyList()
            if (seasons.isEmpty()) {
                android.util.Log.w("FlameTV", "TMDB returned no seasons for id=$resolvedId")
                _libraryShowEpisodes.value = emptyList()
                _libraryShowEpisodesLoading.value = false
                return@launch
            }
            // Fetch all seasons concurrently.
            val allEpisodes = coroutineScope {
                seasons.map { season ->
                    async {
                        runCatching { TmdbClient.api.getSeason(key, resolvedId, season.seasonNumber).episodes }
                            .onFailure { android.util.Log.e("FlameTV", "TMDB getSeason failed for id=$resolvedId season=${season.seasonNumber}", it) }
                            .getOrNull().orEmpty()
                    }
                }.awaitAll().flatten().sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
            }
            _libraryShowEpisodes.value = allEpisodes
            _libraryShowEpisodesLoading.value = false
        }
    }

    /** How many titles a single Discover "page" shows. TMDB returns ~20
     *  results per API page, so we fetch 5 API pages per UI page (~100 titles). */
    private val DISCOVER_TITLES_PER_PAGE = 100
    private val DISCOVER_TMDB_PAGES_PER_UI_PAGE = 5
    /** Max UI pages per category: 20 × 100 = 2000 titles. */
    private val DISCOVER_MAX_UI_PAGES = 20

    /** TMDB watch-provider IDs per streaming platform (US region).
     *  See https://developers.themoviedb.org/3/watch-providers/get-available-regions
     *  for the full list. */
    private object StreamPlatform {
        data class Provider(
            val name: String,
            val providerId: Int,
            val mediaTypes: List<String> // "movie", "tv", or both
        )
        val all = listOf(
            Provider("Netflix", 8, listOf("movie", "tv")),
            Provider("Amazon Prime Video", 9, listOf("movie", "tv")),
            Provider("Hulu", 15, listOf("movie", "tv")),
            Provider("Disney+", 337, listOf("movie", "tv")),
            Provider("HBO Max", 384, listOf("movie", "tv")),
            Provider("Apple TV+", 350, listOf("movie", "tv")),
            Provider("Paramount+", 531, listOf("movie", "tv")),
            Provider("Peacock", 356, listOf("movie", "tv")),
            Provider("Crunchyroll", 299, listOf("tv")),
            Provider("Starz", 352, listOf("movie", "tv"))
        )
    }

    private var discoverMovieUiPage = 1
    private var discoverTvUiPage = 1
    private var discoverMovieDone = false
    private var discoverTvDone = false
    private var discoverMovieTotalTitles = 0
    private var discoverTvTotalTitles = 0

    init {
        // Keep the Discover "Requested" markers correct after a restart.
        refreshRequestQueue()
        // Direct link (Wi-Fi Direct): on a TV, the moment the direct group
        // with the phone forms, point this install at the phone's server
        // over the p2p address and sync - no router needed. When the
        // group drops, fall back to normal LAN auto-discovery.
        viewModelScope.launch {
            DirectLink.state.collect { onDirectStateChanged(it) }
        }
    }

    /** Server URL currently applied because of an active direct link, so
     *  the same link is not re-applied (and re-synced) on every emission. */
    @Volatile
    private var appliedDirectUrl: String? = null

    private suspend fun onDirectStateChanged(st: DirectState) {
        val owner = st.ownerAddress
        if (st.groupFormed && !st.isGroupOwner && !owner.isNullOrBlank()) {
            // ONE server for everything: the phone's Termux server on
            // port 8000 serves the library (+ incomplete titles via
            // /library/torrents), app updates (APK + version manifest)
            // and Play-now streaming - on the LAN address and on the
            // direct address alike (192.168.49.1:8000 here). Always use
            // it over direct; never settle for the built-in :8100 server
            // (finished files only). The phone's flametv-media-p2p
            // binder serves 49.1:8000 whenever the group is up, and the
            // every-minute auto-sync retries the saved :8000 URL until
            // it answers.
            val url = FlameServer.baseForHost(owner)
            if (appliedDirectUrl == url) return
            appliedDirectUrl = url
            val direct = preferences.settings.first().copy(serverUrl = url)
            // mirrorForHosting=false: these are the PHONE's credentials
            // for reaching its server, never this TV's hosting secret.
            preferences.save(direct, mirrorForHosting = false)
            _syncStatus.value = "Direct link to the phone at $url - syncing library…"
            syncVirtualFolder(direct, mirrorForHosting = false)
            // The link just came up: the launch-time update check ran
            // before the phone was reachable. Force a fresh check now so
            // a mirror update downloads automatically over the direct
            // link (bypassing the 6-hour throttle).
            checkForUpdates(force = true)
            // Start the UDP listener so the phone can force-update this TV
            startForceUpdateListener(getApplication())
        } else if (!st.groupFormed && appliedDirectUrl != null) {
            // Stop the UDP listener when the direct link drops
            udpUpdateListenerThread?.interrupt()
            udpUpdateListenerThread = null
            appliedDirectUrl = null
            val current = preferences.settings.first()
            if (current.serverUrl.contains("192.168.49.")) {
                preferences.save(current.copy(serverUrl = ""), mirrorForHosting = false)
                _syncStatus.value = "Direct link ended - rediscovering server on Wi-Fi…"
                autoSetupAndSync()
            }
        }
    }

    /** Manual "Reconnect direct link" (Server Setup): phone re-broadcasts,
     *  TV re-joins the phone; if already connected, re-applies the direct
     *  server URL and re-syncs immediately. */
    fun reconnectDirectLink() {
        val app = getApplication<Application>()
        DirectLink.reconnect(app)
        val st = DirectLink.state.value
        if (st.groupFormed && !st.isGroupOwner && !st.ownerAddress.isNullOrBlank()) {
            viewModelScope.launch {
                appliedDirectUrl = null // force re-apply + re-sync below
                onDirectStateChanged(DirectLink.state.value)
            }
        }
    }

    /** Manual peer pick (Server Setup list) when automation chose wrong. */
    fun connectDirectPeer(device: WifiP2pDevice) {
        DirectLink.connectTo(getApplication(), device)
    }

    fun startDirectBroadcast() {
        DirectLink.startBroadcast(getApplication())
    }

    fun stopDirectBroadcast() {
        DirectLink.stopBroadcast(getApplication())
    }

    fun disconnectDirectLink() {
        DirectLink.disconnect(getApplication())
    }

    private val _latestRelease = MutableStateFlow<ReleaseInfo?>(null)
    val latestRelease: StateFlow<ReleaseInfo?> = _latestRelease

    private val _updateProgress = MutableStateFlow<Float?>(null)
    val updateProgress: StateFlow<Float?> = _updateProgress

    private val _updateStatus = MutableStateFlow("")
    val updateStatus: StateFlow<String> = _updateStatus

    /** True when the downloaded APK cannot install over this build because it
     *  was signed with a different key (the one-time v1.2.x → v1.3.0 move). */
    private val _updateNeedsReinstall = MutableStateFlow(false)
    val updateNeedsReinstall: StateFlow<Boolean> = _updateNeedsReinstall

    @Volatile
    private var lastUpdateCheckAt = 0L

    @Volatile
    private var lastDiscoveryAt = 0L

    fun saveSettings(settings: ServerSettings) {
        viewModelScope.launch {
            preferences.save(settings)
            // Restart the built-in server so a just-changed server
            // password (or clearing it) takes effect immediately,
            // including what its mDNS advertisement exposes.
            val app = getApplication<Application>()
            if (preferences.hostServerEnabled.first()) {
                MediaServerService.stop(app)
                MediaServerService.start(app)
            }
        }
    }

    /** Persists the optional TMDB key as soon as it is edited, so a choice
     *  made in Server Setup survives leaving the screen, app restarts and
     *  in-app updates. Never restarts the built-in server. */
    fun saveTmdbKey(key: String) {
        viewModelScope.launch {
            val current = preferences.settings.first()
            if (current.tmdbApiKey != key.trim()) {
                preferences.save(current.copy(tmdbApiKey = key.trim()), mirrorForHosting = false)
            }
        }
    }

    /** Generates a random server auth token and saves it.
     *  The user copies it to the Debian host's FLAMETV_AUTH_TOKEN env var. */
    fun generateServerAuthToken() {
        viewModelScope.launch {
            val token = java.util.UUID.randomUUID().toString().replace("-", "") + java.util.UUID.randomUUID().toString().replace("-", "")
            val current = preferences.settings.first()
            preferences.save(current.copy(serverAuthToken = token), mirrorForHosting = false)
            // Push to the host server so it picks up the token automatically.
            try {
                val base = current.serverUrl.trimEnd('/')
                if (base.isNotBlank()) {
                    withContext(Dispatchers.IO) {
                        val url = java.net.URL("$base/api/auth/token")
                        val conn = url.openConnection() as java.net.HttpURLConnection
                        conn.requestMethod = "POST"
                        conn.doOutput = true
                        conn.setRequestProperty("Content-Type", "application/json")
                        conn.outputStream.use { os ->
                            os.write("""{"token":"$token"}""".toByteArray())
                        }
                        conn.responseCode
                        conn.disconnect()
                    }
                }
            } catch (_: Exception) { }
        }
    }

    /** Persists the TorBox API key as soon as it is edited. */
    fun saveTorboxKey(key: String) {
        viewModelScope.launch {
            val trimmed = key.trim()
            val current = preferences.settings.first()
            if (current.torboxApiKey != trimmed) {
                preferences.save(current.copy(torboxApiKey = trimmed), mirrorForHosting = false)
            }
            // Push to host so other devices (TV) inherit it automatically.
            try {
                val base = current.serverUrl.trimEnd('/')
                if (base.isNotBlank() && trimmed.isNotBlank()) {
                    withContext(Dispatchers.IO) {
                        val url = java.net.URL("$base/api/torbox/key")
                        val conn = url.openConnection() as java.net.HttpURLConnection
                        conn.requestMethod = "POST"
                        conn.doOutput = true
                        conn.setRequestProperty("Content-Type", "application/json")
                        conn.outputStream.use { os ->
                            os.write("""{"key":"$trimmed"}""".toByteArray())
                        }
                        conn.responseCode
                        conn.disconnect()
                    }
                }
            } catch (_: Exception) { }
        }
    }

    private fun currentSettings(): com.flametv.data.repository.ServerSettings =
        runBlocking { preferences.settings.first() }

    /** Poll server for library changes; when the version bumps, reload
     *  the library so newly added/removed titles appear instantly (no APK
     *  reinstall). Toggles autoRefresh. */
    fun watchLibrary(autoRefresh: Boolean = true) {
        if (!autoRefresh) return
        viewModelScope.launch {
            var lastVersion = ""
            var poll = 0
            while (true) {
                try {
                    // Re-check the host's TorBox key even if this device
                    // started with a blank serverUrl or a stale saved key.
                    if (poll % 6 == 0) fetchTorboxKeyFromHost()
                    poll++
                    val base = preferences.settings.first().serverUrl.trimEnd('/')
                    if (base.isNotBlank()) {
                        val version = withContext(Dispatchers.IO) {
                            val url = java.net.URL("$base/api/library/version")
                            val conn = url.openConnection() as java.net.HttpURLConnection
                            conn.requestMethod = "GET"
                            val body = conn.inputStream.bufferedReader().readText()
                            conn.disconnect()
                            runCatching {
                                val m = Regex("\"version\":\"([^\"]*)\"").find(body)
                                m?.groupValues?.get(1).orEmpty()
                            }.getOrElse { "" }
                        }
                        if (version.isNotBlank() && version != lastVersion) {
                            lastVersion = version
                            // Re-sync so new/removed/renamed titles appear instantly.
                            runCatching { syncVirtualFolder(currentSettings()) }
                            loadTorboxItems()
                        }
                    }
                } catch (_: Exception) { }
                try { delay(10_000) } catch (_: CancellationException) { break }
            }
        }
    }

    /** Pull TorBox API key from host if missing locally (TV inherits from phone). */
    fun fetchTorboxKeyFromHost() {
        viewModelScope.launch {
            val current = preferences.settings.first()
            try {
                val base = current.serverUrl.trimEnd('/')
                if (base.isBlank()) return@launch
                val key = withContext(Dispatchers.IO) {
                    val url = java.net.URL("$base/api/torbox/key")
                    val conn = url.openConnection() as java.net.HttpURLConnection
                    conn.requestMethod = "GET"
                    val body = conn.inputStream.bufferedReader().readText()
                    conn.disconnect()
                    // parse "key" field
                    val m = Regex("\"key\"\\s*:\\s*\"([^\"]*)\"").find(body)
                    m?.groupValues?.get(1).orEmpty()
                }
                if (key.isNotBlank()) {
                    val c = preferences.settings.first()
                    if (c.torboxApiKey != key) {
                        preferences.save(c.copy(torboxApiKey = key), mirrorForHosting = false)
                        loadTorboxItems()
                    }
                }
            } catch (_: Exception) { }
        }
    }

    /** Increments a refresh key so TorBoxScreen re-fetches the library.
     *  Called after adding a magnet to see updated download states. */
    fun refreshTorBox() {
        viewModelScope.launch {
            val current = preferences.settings.first()
            val newKey = (current.torboxRefreshKey.orEmpty().toIntOrNull() ?: 0) + 1
            preferences.save(current.copy(torboxRefreshKey = newKey.toString()), mirrorForHosting = false)
        }
    }

    /** Start/Stop the built-in server and remember the choice permanently. */
    fun setHostServerEnabled(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setHostServerEnabled(enabled)
            val app = getApplication<Application>()
            if (enabled) MediaServerService.start(app) else MediaServerService.stop(app)
        }
    }

    /** Persists the auto-skip-opening playback choice across restarts/updates. */
    fun setAutoSkipOpening(enabled: Boolean) {
        viewModelScope.launch {
            preferences.setAutoSkipOpening(enabled)
        }
    }

    suspend fun hostServerEnabled(): Boolean = preferences.hostServerEnabled.first()

    // ---- Discover / request queue ----------------------------------------

    /** Reads the queue + helper status file so the UI can show Requested/
     *  Downloading/Ready without holding the file open. */
    fun refreshRequestQueue() {
        viewModelScope.launch(Dispatchers.IO) {
            refreshRequestQueueNow()
        }
    }

    private suspend fun refreshRequestQueueNow() {
        val app = getApplication<Application>()
        _requestedKeys.value = DownloadRequests.pendingKeys(app)
        _requestStates.value = DownloadRequests.statuses(app)
        // Surface queued / in-progress host downloads in the library with
        // TMDB details so they can be tapped and played as soon as the file
        // lands (phone-only: downloads never run on TV).
        if (DeviceRole.canManageDownloads(app)) {
            refreshDownloads()
        }
    }

    /** Reads the host's download queue + status file and upserts each
     *  in-progress/queued title into Room as an incomplete library row, so
     *  it shows in Movies / TV Shows with its TMDB poster + art once
     *  [enrichMissingPosters] fills it in. Uses a synthetic download:// URL
     *  so multiple queued titles don't collide on the unique url index. */
    private suspend fun refreshDownloads() {
        val app = getApplication<Application>()
        val requests = DownloadRequests.requests(app)
        val states = DownloadRequests.statuses(app)
        if (requests.isEmpty()) return
        for (req in requests) {
            try {
                val state = states[req.key] ?: "queued"
                val done = state == "downloaded"
                val url = "download://${req.key}"
                val existing = database.mediaItemDao().getByUrl(url)
                val item = MediaItemEntity(
                    id = existing?.id ?: 0,
                    url = url,
                    fileName = req.title,
                    title = req.title,
                    year = req.year,
                    season = req.season,
                    episode = req.episode,
                    isTv = req.mediaType == "tv",
                    tmdbId = if (req.tmdbId > 0) req.tmdbId else null,
                    overview = "",
                    posterUrl = "",
                    backdropUrl = "",
                    rating = 0f,
                    addedAt = req.createdAt,
                    incomplete = !done,
                    streamHash = "",
                    downloadPercent = if (done) 1.0f else 0f
                )
                if (existing != null) {
                    database.mediaItemDao().update(item)
                } else {
                    database.mediaItemDao().insertAll(listOf(item))
                }
            } catch (_: Exception) {
                // Skip rows that fail to write
            }
        }
    }

    /**
     * Loads TMDB's trending rows plus the first page of the full movie/TV
     * catalogue (discover). Only metadata is fetched - no video bytes, no
     * device storage. Missing rows are omitted when a call fails, so a flaky
     * network does not blank the whole screen.
     */
    fun loadDiscover() {
        if (_discoverLoading.value) return
        viewModelScope.launch(Dispatchers.IO) {
            _discoverLoading.value = true
            _discoverStatus.value = "Loading titles…"
            try {
                val key = tmdbApiKey()
                val rows = ArrayList<DiscoverRow>()
                suspend fun add(
                    title: String,
                    mediaType: String,
                    block: suspend () -> List<TmdbItem>
                ) {
                    runCatching { block() }.getOrNull()
                        ?.filter { it.id != 0 && it.displayTitle.isNotBlank() }
                        ?.distinctBy { it.id }
                        ?.takeIf { it.isNotEmpty() }
                        ?.let {
                            rows.add(DiscoverRow(title, mediaType, it))
                            // Publish incrementally so Home renders Most Popular /
                            // Trending right away instead of waiting for all rows.
                            _discoverRows.value = rows.toList()
                        }
                }
                var catalogSize = 0
                if (key.isNotBlank()) {
                    // Initial load: 100 titles per category (5 TMDB API pages each).
                    add("Trending Movies", "movie") {
                        TmdbClient.api.trendingMovies(key).results
                    }
                    add("Trending TV Shows", "tv") {
                        TmdbClient.api.trendingTv(key).results
                    }
                    add("Most Popular Movies", "movie") {
                        TmdbClient.api.popularMovies(key).results
                    }
                    add("Most Popular TV Shows", "tv") {
                        TmdbClient.api.popularTv(key).results
                    }
                    // Streaming-platform rows: TMDB titles available on each
                    // platform (watch-provider filter, US region). Kept small
                    // (one API page each) so the screen stays snappy.
                    for (plat in StreamPlatform.all) {
                        if ("movie" in plat.mediaTypes) {
                            add("${plat.name} Movies", "movie") {
                                TmdbClient.api.discoverMovies(
                                    key,
                                    page = 1,
                                    withWatchProviders = plat.providerId.toString(),
                                    watchRegion = "US"
                                ).results
                            }
                        }
                        if ("tv" in plat.mediaTypes) {
                            add("${plat.name} TV Shows", "tv") {
                                TmdbClient.api.discoverTv(
                                    key,
                                    page = 1,
                                    withWatchProviders = plat.providerId.toString(),
                                    watchRegion = "US"
                                ).results
                            }
                        }
                    }
                    add("All Movies", "movie") {
                        val items = mutableListOf<TmdbItem>()
                        for (p in 1..DISCOVER_TMDB_PAGES_PER_UI_PAGE) {
                            val page = runCatching {
                                TmdbClient.api.discoverMovies(key, page = p)
                            }.getOrNull()
                            val pageResults = page?.results.orEmpty()
                                .filter { it.id != 0 && it.displayTitle.isNotBlank() }
                            items.addAll(pageResults)
                            catalogSize += page?.totalResults ?: 0
                            if (pageResults.isEmpty()) break
                        }
                        discoverMovieUiPage = DISCOVER_TMDB_PAGES_PER_UI_PAGE
                        discoverMovieTotalTitles = items.size
                        items.distinctBy { it.id }.take(DISCOVER_TITLES_PER_PAGE)
                    }
                    add("All TV Shows", "tv") {
                        val items = mutableListOf<TmdbItem>()
                        for (p in 1..DISCOVER_TMDB_PAGES_PER_UI_PAGE) {
                            val page = runCatching {
                                TmdbClient.api.discoverTv(key, page = p)
                            }.getOrNull()
                            val pageResults = page?.results.orEmpty()
                                .filter { it.id != 0 && it.displayTitle.isNotBlank() }
                            items.addAll(pageResults)
                            catalogSize += page?.totalResults ?: 0
                            if (pageResults.isEmpty()) break
                        }
                        discoverTvUiPage = DISCOVER_TMDB_PAGES_PER_UI_PAGE
                        discoverTvTotalTitles = items.size
                        items.distinctBy { it.id }.take(DISCOVER_TITLES_PER_PAGE)
                    }
                } else {
                    _discoverStatus.value =
                        "Add your free TMDB API key in Server Setup to load Popular/Trending and Netflix/Prime/Hulu/HBO Max/Paramount catalogues."
                }
                // Keyless providers alongside TMDB (not a fallback): extra
                // rails of popular movies/shows from YTS and TVmaze.
                add("YTS Movies", "movie") {
                    ExternalCatalog.ytsMovies()
                }
                add("TVmaze Shows", "tv") {
                    ExternalCatalog.tvMazeShows()
                }
                add("Anime - Jikan", "tv") {
                    ExternalCatalog.jikanAnime()
                }
                add("Anime - AniList", "tv") {
                    ExternalCatalog.anilistAnime()
                }
                add("Archive.org Movies", "movie") {
                    ExternalCatalog.archiveMovies()
                }
                discoverMovieUiPage = DISCOVER_TMDB_PAGES_PER_UI_PAGE
                discoverTvUiPage = DISCOVER_TMDB_PAGES_PER_UI_PAGE
                discoverMovieDone = false
                discoverTvDone = false
                _discoverMoreAvailable.value = rows.any {
                    it.title == "All Movies" || it.title == "All TV Shows"
                }
                _discoverRows.value = rows
                _discoverStatus.value = when {
                    rows.isEmpty() && key.isBlank() ->
                        "Add your free TMDB API key in Server Setup to load Popular/Trending and Netflix/Prime/Hulu/HBO Max/Paramount catalogues."
                    rows.isEmpty() ->
                        "No catalogue titles loaded. Check TMDB key and internet connection."
                    key.isBlank() ->
                        "Showing keyless sources. Add TMDB API key in Server Setup for Popular/Trending and Netflix/Prime/Hulu/HBO Max/Paramount."
                    else ->
                        "Tap a poster to play instantly, or Download/Stream." +
                            if (catalogSize > 0) "  $catalogSize titles in catalogue." else ""
                }
            } catch (e: Exception) {
                _discoverStatus.value = "Could not load TMDB: ${e.message}"
            } finally {
                _discoverLoading.value = false
            }
        }
    }

    /**
     * Load the streaming service / Stremio addon catalogue once if it has not
     * been fetched yet. Called by HomeScreen and DiscoverScreen on entry so
     * the home page always renders Most Popular, Trending and per-provider rows.
     */
    fun loadCatalogIfNeeded() {
        if (_discoverRows.value.isEmpty()) loadDiscover()
        if (_addonSources.value.isEmpty()) refreshAddonSources()
    }

    /** Refresh configured stream sources from the host (GET /api/addons). */
    fun refreshAddonSources() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val json = StreamClient.addons(preferences.settings.first())
                val list = json.optJSONArray("addons") ?: JSONArray()
                val parsed = ArrayList<AddonSource>()
                for (i in 0 until list.length()) {
                    val a = list.optJSONObject(i) ?: continue
                    val id = a.optString("id").ifBlank { continue }
                    parsed.add(
                        AddonSource(
                            id = id,
                            name = a.optString("name").ifBlank { id },
                            enabled = a.optBoolean("enabled", true),
                            health = a.optString("health", "healthy"),
                            latencyMs = a.optInt("latency_ms", 0),
                            lastError = a.optString("last_error")
                        )
                    )
                }
                _addonSources.value = parsed.sortedByDescending { it.enabled }
            } catch (e: Exception) {
                // Older hosts may not expose /api/addons; keep any prior list.
            }
        }
    }

    /** Start TorBox device-code authentication from the TV. */
    fun startTorBoxAuth() {
        torboxPollJob?.cancel()
        _torboxAuthState.value = TorBoxAuthState.Starting
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val json = StreamClient.torboxDeviceStart(preferences.settings.first())
                if (json.optBoolean("ok", false)) {
                    val userCode = json.optString("user_code")
                    val deviceCode = json.optString("device_code")
                    val url = json.optString("verification_url")
                    _torboxAuthState.value = TorBoxAuthState.WaitingForUser(
                        userCode = userCode, deviceCode = deviceCode, verificationUrl = url
                    )
                    // Poll for token
                    torboxPollJob = viewModelScope.launch(Dispatchers.IO) {
                        while (isActive) {
                            kotlinx.coroutines.delay(5000)
                            try {
                                val tokenJson = StreamClient.torboxDeviceToken(preferences.settings.first(), deviceCode)
                                if (tokenJson.optBoolean("ok", false) && !tokenJson.optBoolean("pending", false)) {
                                    val token = tokenJson.optString("token")
                                    if (token.isNotBlank()) {
                                        // Save to host config via env (host already updated in-memory)
                                        _torboxAuthState.value = TorBoxAuthState.Authenticated(token)
                                        return@launch
                                    }
                                }
                            } catch (e: Exception) {
                                // Keep polling
                            }
                        }
                    }
                } else {
                    _torboxAuthState.value = TorBoxAuthState.Error(json.optString("detail", "Failed to start"))
                }
            } catch (e: Exception) {
                _torboxAuthState.value = TorBoxAuthState.Error(e.message ?: "Unknown error")
            }
        }
    }

    /** Cancel TorBox auth polling. */
    fun cancelTorBoxAuth() {
        torboxPollJob?.cancel()
        torboxPollJob = null
        _torboxAuthState.value = TorBoxAuthState.Idle
    }

    /** Refresh AI provider status from the host (GET /api/ai/status). Fail-safe: never blocks UI. */
    fun refreshAIStatus() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                playerPreferences.migratePlaybackPrefs()
                val settings = preferences.settings.first()
                val json = StreamClient.aiStatus(settings)
                _aiStatus.value = fromJson(json)
            } catch (e: Exception) {
                _aiStatus.value = AIStatus(
                    provider = "local-only",
                    enabled = false,
                    lastError = e.message
                )
            }
        }
    }

    /**
     * Appends the next catalogue page (100 titles = 5 TMDB API pages) to the
     * "All Movies" / "All TV Shows" rails so every TMDB title can be browsed
     * (and streamed) on phone and TV. Stops at 20 UI pages = 2000 titles per
     * category.
     */
    fun loadMoreDiscover() {
        if (_discoverLoading.value) return
        if (!_discoverMoreAvailable.value) return
        viewModelScope.launch(Dispatchers.IO) {
            _discoverLoading.value = true
            try {
                val key = tmdbApiKey()
                if (key.isBlank()) return@launch
                var added = 0

                // Movies: fetch DISCOVER_TMDB_PAGES_PER_UI_PAGE API pages
                // (~100 titles) per UI page click.
                val nextMovieUiPage = discoverMovieUiPage + 1
                if (!discoverMovieDone && nextMovieUiPage <= DISCOVER_MAX_UI_PAGES &&
                    discoverMovieTotalTitles < DISCOVER_MAX_UI_PAGES * DISCOVER_TITLES_PER_PAGE
                ) {
                    val items = mutableListOf<TmdbItem>()
                    val startPage = discoverMovieUiPage + 1
                    val endPage = startPage + DISCOVER_TMDB_PAGES_PER_UI_PAGE - 1
                    for (p in startPage..endPage) {
                        val page = runCatching {
                            TmdbClient.api.discoverMovies(key, page = p)
                        }.getOrNull()
                        val pageResults = page?.results.orEmpty()
                            .filter { it.id != 0 && it.displayTitle.isNotBlank() }
                        items.addAll(pageResults)
                        if (pageResults.isEmpty()) break
                    }
                    val newItems = items.distinctBy { it.id }
                        .take(DISCOVER_TITLES_PER_PAGE - discoverMovieTotalTitles %
                        DISCOVER_TITLES_PER_PAGE.coerceAtLeast(1))
                    if (newItems.isEmpty()) {
                        discoverMovieDone = true
                    } else {
                        discoverMovieUiPage = nextMovieUiPage
                        discoverMovieTotalTitles += newItems.size
                        appendDiscoverRow("All Movies", "movie", newItems)
                        added += newItems.size
                    }
                }

                val nextTvUiPage = discoverTvUiPage + 1
                if (!discoverTvDone && nextTvUiPage <= DISCOVER_MAX_UI_PAGES &&
                    discoverTvTotalTitles < DISCOVER_MAX_UI_PAGES * DISCOVER_TITLES_PER_PAGE
                ) {
                    val items = mutableListOf<TmdbItem>()
                    val startPage = discoverTvUiPage + 1
                    val endPage = startPage + DISCOVER_TMDB_PAGES_PER_UI_PAGE - 1
                    for (p in startPage..endPage) {
                        val page = runCatching {
                            TmdbClient.api.discoverTv(key, page = p)
                        }.getOrNull()
                        val pageResults = page?.results.orEmpty()
                            .filter { it.id != 0 && it.displayTitle.isNotBlank() }
                        items.addAll(pageResults)
                        if (pageResults.isEmpty()) break
                    }
                    val newItems = items.distinctBy { it.id }
                        .take(DISCOVER_TITLES_PER_PAGE - discoverTvTotalTitles %
                        DISCOVER_TITLES_PER_PAGE.coerceAtLeast(1))
                    if (newItems.isEmpty()) {
                        discoverTvDone = true
                    } else {
                        discoverTvUiPage = nextTvUiPage
                        discoverTvTotalTitles += newItems.size
                        appendDiscoverRow("All TV Shows", "tv", newItems)
                        added += newItems.size
                    }
                }

                _discoverMoreAvailable.value = !(discoverMovieDone && discoverTvDone) &&
                    (discoverMovieTotalTitles < DISCOVER_MAX_UI_PAGES * DISCOVER_TITLES_PER_PAGE ||
                     discoverTvTotalTitles < DISCOVER_MAX_UI_PAGES * DISCOVER_TITLES_PER_PAGE)
                _discoverStatus.value = if (added == 0) {
                    "Reached the end of the TMDB catalogue."
                } else {
                    "Loaded $added more title(s) · " +
                        "movie page $discoverMovieUiPage/$DISCOVER_MAX_UI_PAGES, " +
                        "TV page $discoverTvUiPage/$DISCOVER_MAX_UI_PAGES"
                }
            } finally {
                _discoverLoading.value = false
            }
        }
    }

    private fun appendDiscoverRow(title: String, mediaType: String, items: List<TmdbItem>) {
        val current = _discoverRows.value.toMutableList()
        val index = current.indexOfFirst { it.title == title }
        if (index < 0) {
            current.add(DiscoverRow(title, mediaType, items.distinctBy { it.id }))
        } else {
            val merged = (current[index].items + items).distinctBy { it.id }
            current[index] = current[index].copy(items = merged)
        }
        _discoverRows.value = current
    }

    /** Remote TMDB search (library files also have their own local Search). */
    fun searchTmdb(query: String) {
        val q = query.trim()
        if (q.isBlank()) {
            _discoverStatus.value = "Type a title to search TMDB."
            return
        }
        if (_discoverLoading.value) return
        viewModelScope.launch(Dispatchers.IO) {
            _discoverLoading.value = true
            _discoverStatus.value = "Searching TMDB for “$q”…"
            try {
                val key = tmdbApiKey()
                if (key.isBlank()) {
                    _discoverStatus.value =
                        "Add your free TMDB API key in Server Setup to search titles."
                    return@launch
                }
                val hits = TmdbClient.api.searchMulti(key, q).results
                    .filter { it.mediaType == "movie" || it.mediaType == "tv" }
                    .filter { it.id != 0 && it.displayTitle.isNotBlank() }
                    .take(30)
                _discoverSearchResults.value = hits
                _discoverStatus.value = if (hits.isEmpty()) {
                    "No TMDB matches for “$q”."
                } else {
                    "${hits.size} match(es) for “$q”."
                }
            } catch (e: Exception) {
                _discoverStatus.value = "TMDB search failed: ${e.message}"
            } finally {
                _discoverLoading.value = false
            }
        }
    }

    /** Phone-only: queue a TMDB title for the Termux downloader. */
    fun requestTitle(item: TmdbItem, mediaType: String) {
        val app = getApplication<Application>()
        if (!DeviceRole.canManageDownloads(app)) {
            _requestMessage.value = DeviceRole.automationBlockedReason()
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val result = DownloadRequests.enqueue(
                app,
                DownloadRequest.fromTmdb(item, mediaType)
            )
            _requestMessage.value = describe(result, item.displayTitle)
            if (result == EnqueueResult.QUEUED || result == EnqueueResult.DUPLICATE) {
                refreshRequestQueueNow()
            }
        }
    }

    /** Phone-only: queue a magnet or .torrent URL that the user supplied. */
    fun requestMagnet(title: String, link: String) {
        val app = getApplication<Application>()
        if (!DeviceRole.canManageDownloads(app)) {
            _requestMessage.value = DeviceRole.automationBlockedReason()
            return
        }
        val clean = link.trim()
        if (!(clean.startsWith("magnet:", ignoreCase = true) ||
                clean.startsWith("http://", ignoreCase = true) ||
                clean.startsWith("https://", ignoreCase = true))
        ) {
            _requestMessage.value =
                "Paste a magnet: link or an http(s) .torrent URL."
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            val result = DownloadRequests.enqueue(
                app,
                DownloadRequest.fromMagnet(title, clean)
            )
            _requestMessage.value = describe(result, title.ifBlank { "this download" })
            if (result == EnqueueResult.QUEUED || result == EnqueueResult.DUPLICATE) {
                refreshRequestQueueNow()
            }
        }
    }

    private fun describe(result: EnqueueResult, title: String): String = when (result) {
        EnqueueResult.QUEUED ->
            "Queued “$title”. The phone downloader will fetch it into the virtual folder."
        EnqueueResult.DUPLICATE ->
            "“$title” is already in the download queue."
        EnqueueResult.BLOCKED -> DeviceRole.automationBlockedReason()
        EnqueueResult.ERROR ->
            "Could not write the queue. Grant file access in Server Setup, then try again."
    }

    // ---- Play now (stream & auto-evict) ----------------------------------

    /**
     * Starts an instant stream from the phone/Termux host. The host streams
     * the torrent through TorrServer (prioritising the pieces being read)
     * over HTTP; this device (phone *or* TV) only plays the stream and
     * stores nothing. [endStream] deletes the host's temporary copy.
     */
    fun playNow(item: TmdbItem, mediaType: String) {
        val title = item.displayTitle
        if (title.isBlank() || item.id == 0) return
        val year = (item.releaseDate ?: item.firstAirDate)?.take(4)?.toIntOrNull()
        beginStream(
            title = title,
            tmdbId = item.id,
            mediaType = mediaType,
            year = year,
            season = null,
            episode = null,
            hash = null,
            posterUrl = item.posterUrl(),
            overview = item.overview
        )
    }

    /**
     * Stream via host candidate search: asks the host for every matching
     * source (ranked). One candidate auto-starts; several open the picker
     * ([streamCandidates]); none reports the host's reason. A host without
     * /stream/candidates (pre-1.6.7 server) falls back to direct [playNow].
     */
    fun searchStreamCandidates(item: TmdbItem, mediaType: String) {
        val title = item.displayTitle
        if (title.isBlank() || item.id == 0) return
        val year = (item.releaseDate ?: item.firstAirDate)?.take(4)?.toIntOrNull()
        _streamMessage.value = ""
        _streamCandidates.value = null
        _streamCandidatesLoading.value = true
        candidateJob?.cancel()
        candidateJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val settings = preferences.settings.first()
                val (found, detail) = StreamClient.candidates(
                    settings = settings,
                    title = title,
                    tmdbId = item.id,
                    mediaType = mediaType,
                    year = year
                )
                _streamCandidatesLoading.value = false
                when {
                    found.isEmpty() -> _streamMessage.value =
                        detail.ifBlank { "No streamable source found for \u201c$title\u201d." }
                    found.size == 1 && !found[0].overBudget ->
                        beginStream(
                            title = title, tmdbId = item.id, mediaType = mediaType,
                            year = year, season = null, episode = null, hash = null,
                            posterUrl = item.posterUrl(), overview = item.overview,
                            magnet = found[0].magnet.ifBlank { null },
                            torrentUrl = found[0].torrentUrl.ifBlank { null }
                        )
                    else -> _streamCandidates.value = found
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _streamCandidatesLoading.value = false
                // Older host without the candidates endpoint: stream direct.
                playNow(item, mediaType)
            }
        }
    }

    /** User picked a candidate in the Stream picker: start it on the host. */
    fun pickStreamCandidate(item: TmdbItem, mediaType: String, candidate: com.flametv.data.network.StreamCandidate) {
        dismissStreamCandidates()
        val title = item.displayTitle
        if (title.isBlank() || item.id == 0) return
        val year = (item.releaseDate ?: item.firstAirDate)?.take(4)?.toIntOrNull()
        beginStream(
            title = title, tmdbId = item.id, mediaType = mediaType, year = year,
            season = null, episode = null, hash = null,
            posterUrl = item.posterUrl(), overview = item.overview,
            magnet = candidate.magnet.ifBlank { null },
            torrentUrl = candidate.torrentUrl.ifBlank { null }
        )
    }

    fun dismissStreamCandidates() {
        candidateJob?.cancel()
        _streamCandidates.value = null
        _streamCandidatesLoading.value = false
    }

    /** True when an untried candidate remains after the current one. Used by
     *  the player's error/stall auto-fallback for every stream type. */
    fun hasRemainingStreamFallbacks(): Boolean = nextUntriedCandidateIndex() >= 0

    /** Persist the last working source URL for cross-session reuse. */
    fun saveWorkingSource(url: String) {
        if (url.isBlank()) return
        viewModelScope.launch {
            try {
                playerPreferences.update { it.copy(lastWorkingSource = url) }
            } catch (_: Exception) { }
        }
    }

    /** Next untried candidate for auto-fallback, or null when all were tried. */
    fun nextFallbackCandidate(): StreamCandidate? {
        val idx = nextUntriedCandidateIndex()
        if (idx < 0) return null
        return internetStreamCandidates.getOrNull(idx)
    }

    /** Move to the next best untried candidate (auto-fallback path). */
    fun advanceStreamCandidate() {
        val hasPlaybackContext = libraryPlaybackItem != null || _streamPlayback.value != null
        if (!hasPlaybackContext) return
        val nextIndex = nextUntriedCandidateIndex()
        if (nextIndex < 0) {
            val title = _streamPlayback.value?.title
                ?: libraryPlaybackItem?.title.orEmpty()
            _streamMessage.value =
                "None of the ${internetStreamCandidates.size} sources worked for “$title”."
            return
        }
        selectStreamCandidate(nextIndex)
    }

    /** User picked a source in the PlayerScreen dropdown. */
    fun selectStreamCandidate(index: Int) {
        if (index !in internetStreamCandidates.indices) return
        val libraryItem = libraryPlaybackItem
        val current = _streamPlayback.value
        if (libraryItem == null && current == null) return
        _streamMessage.value = ""
        streamCurrentIndex = index
        refreshStreamSourceOptions()
        val candidate = internetStreamCandidates[index]
        val needsResolve = candidate.kind == StreamCandidate.Kind.LOCAL_TORRSERVER &&
            candidate.url.isNullOrBlank()
        if (libraryItem != null) {
            if (needsResolve) launchLibraryPlaybackResolution(candidate, libraryItem)
            else applyLibraryCandidate(candidate)
        } else {
            val title = current?.title.orEmpty()
            if (needsResolve) launchPlaybackResolution(candidate, title)
            else applyStreamCandidate(candidate)
        }
    }

    /** User picked a source in the PlayerScreen dropdown (unified overload). */
    fun selectStreamCandidate(candidate: StreamCandidate) {
        val index = internetStreamCandidates.indexOfFirst {
            it === candidate || it == candidate
        }
        if (index >= 0) selectStreamCandidate(index)
    }

    /**
     * Resolves an external internet stream for a Discover/Search item that
     * is *not* in the local library. Calls the host's /api/resolve
     * (Orion first, yt-dlp fallback, English audio filtered) and plays
     * the winning https:// URL directly — no torrent session on the host,
     * so [endStream] has nothing to stop (sessionId is blank).
     */
    fun resolveAndStreamInternet(item: TmdbItem, mediaType: String, season: Int? = null, episode: Int? = null) {
        val title = item.displayTitle
        if (title.isBlank() || item.id == 0) return
        val year = (item.releaseDate ?: item.firstAirDate)?.take(4)?.toIntOrNull()
        playbackMeta = PlaybackMeta(
            title = title, tmdbId = item.id, mediaType = mediaType,
            year = year, season = season, episode = episode
        )
        _streamMessage.value = ""
        _streamCandidates.value = null
        _streamCandidatesLoading.value = false
        _streamPlayback.value = null
        _streamStatus.value = StreamStatus(
            title = title,
            state = "starting",
            detail = "Finding best English stream…"
        )
        candidateJob?.cancel()
        resetStreamFallbacks()
        candidateJob = viewModelScope.launch(Dispatchers.IO) {
            try {
                val settings = preferences.settings.first()
                // IMDb id via TMDB external_ids (uses the baked-in/
                // user TMDB key): enables the host's TorrentsDB +
                // Torrentio magnet fallbacks when Orion is unavailable.
                val imdbId = if (settings.tmdbApiKey.isNotBlank()) {
                    runCatching {
                        if (mediaType == "tv") {
                            TmdbClient.api.getTvExternalIds(settings.tmdbApiKey, item.id).imdbId
                        } else {
                            TmdbClient.api.getMovieExternalIds(settings.tmdbApiKey, item.id).imdbId
                        }
                    }.getOrNull()
                } else null
                // Base order: last successful base first (avoids walking all
                // three every time), then the saved server, then the prewired
                // Debian hosts. If the hotspot has no torrent the LAN host
                // may still have it (and vice versa).
                val isTv = DeviceRole.isTelevision(appContext)
                val baseUrl = if (isTv) {
                    FlameServer.DEBIAN_HOTSPOT_BASE
                } else {
                    settings.serverUrl
                }
                val bases = buildList {
                    add(baseUrl)
                    add(lastSuccessfulBase)
                    add(settings.serverUrl)
                    add(FlameServer.DEBIAN_HOTSPOT_BASE)
                    add(FlameServer.libraryBase(appContext))
                }.filter { it.isNotBlank() }.distinct()
                var resolvedResult: StreamClient.ResolvedStream? = null
                var lastError: Exception? = null
                for (base in bases) {
                    try {
                        val candidate = StreamClient.resolveExternal(
                            settings = settings.copy(serverUrl = base),
                            title = title,
                            tmdbId = item.id,
                            mediaType = mediaType,
                            year = year,
                            season = season,
                            episode = episode,
                            imdbId = imdbId
                        )
                        if (candidate.candidates.any { it.url.isNotBlank() || it.magnet.isNotBlank() }) {
                            resolvedResult = candidate
                            lastSuccessfulBase = base
                            break
                        }
                    } catch (e: Exception) {
                        lastError = e
                    }
                }
                val resolved = resolvedResult
                // Client-side crawler: search public torrent indexers for more
                // streams per title, in parallel with the host's /api/resolve.
                val crawlerCandidates = runCatching {
                    titleStreamCrawler.searchForTitle(
                        title = title,
                        year = year,
                        season = season,
                        episode = episode,
                        maxPerIndexer = 8
                    )
                }.getOrDefault(emptyList())

                val resolvedCandidates = resolved?.candidates
                    ?.mapNotNull(::resolvedToStreamCandidate)
                    ?: emptyList()
                val allRawCandidates = resolvedCandidates + crawlerCandidates
                val candidates = rankCandidates(allRawCandidates, settings)
                if (candidates.isEmpty()) {
                    val magnet = resolved?.candidates
                        ?.firstOrNull { it.magnet.isNotBlank() }?.magnet
                        ?: resolved?.magnet
                    if (magnet.isNullOrBlank()) throw IllegalStateException("no stream found")
                    val label = resolved?.provider?.ifBlank { "TorrServer" } ?: "TorrServer"
                    val fallbackCandidate = StreamCandidate(
                        label = label,
                        kind = StreamCandidate.Kind.LOCAL_TORRSERVER,
                        magnet = magnet
                    )
                    streamCurrentIndex = 0
                    internetStreamCandidates = listOf(fallbackCandidate)
                    refreshStreamSourceOptions()
                    val playable = StreamResolver.resolve(
                        settings = settings,
                        candidate = fallbackCandidate,
                        title = title,
                        tmdbId = item.id,
                        mediaType = mediaType,
                        year = year,
                        season = season,
                        episode = episode,
                        onStatus = { status -> _streamStatus.value = status }
                    )
                    _streamStatus.value = null
                    _streamPlayback.value = StreamPlayback(
                        sessionId = playable.sessionId,
                        title = title,
                        url = playable.url,
                        fileName = playable.fileName.ifBlank {
                            playable.url.substringAfterLast('/').substringBefore('?')
                        },
                        posterUrl = item.posterUrl(),
                        overview = item.overview,
                        tmdbId = item.id,
                        mediaType = mediaType,
                        sizeBytes = 0L,
                        sourceLabel = "Internet stream · $label",
                        headers = playable.headers,
                        subtitles = resolved?.subtitles.orEmpty(),
                        mime = playable.mime,
                        isInternet = true
                    )
                    return@launch
                }
                streamCurrentIndex = 0
                internetStreamCandidates = candidates
                refreshStreamSourceOptions()
                val first = candidates[0]
                val playable = if (first.kind == StreamCandidate.Kind.LOCAL_TORRSERVER &&
                    first.url.isNullOrBlank()
                ) {
                    StreamResolver.resolve(
                        settings = settings,
                        candidate = first,
                        title = title,
                        tmdbId = item.id,
                        mediaType = mediaType,
                        year = year,
                        season = season,
                        episode = episode,
                        onStatus = { status -> _streamStatus.value = status }
                    )
                } else {
                    StreamResolver.resolve(
                        settings = settings,
                        candidate = first,
                        title = title,
                        tmdbId = item.id,
                        mediaType = mediaType,
                        year = year,
                        season = season,
                        episode = episode
                    )
                }
                _streamStatus.value = null
                _streamPlayback.value = StreamPlayback(
                    sessionId = playable.sessionId,
                    title = title,
                    url = playable.url,
                    fileName = playable.fileName.ifBlank {
                        playable.url.substringAfterLast('/').substringBefore('?')
                    },
                    posterUrl = item.posterUrl(),
                    overview = item.overview,
                    tmdbId = item.id,
                    mediaType = mediaType,
                    sizeBytes = 0L,
                    sourceLabel = "Internet stream · " + first.label.ifBlank { "internet" },
                    headers = playable.headers,
                    subtitles = resolved?.subtitles.orEmpty(),
                    mime = playable.mime ?: first.mime,
                    isInternet = true
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _streamStatus.value = null
                _streamMessage.value =
                    "Could not find an English stream for \u201c$title\u201d: ${e.message}"
            }
        }
    }

    /**
     * Streams an in-progress library download in place: the host attaches
     * to the existing torrent (by hash) instead of fetching a second copy.
     * Used for incomplete titles shown in the library.
     */
    fun streamLibraryTitle(item: MediaItemEntity) {
        val title = item.title.ifBlank { item.fileName.substringBeforeLast('.') }
        if (title.isBlank()) return
        beginStream(
            title = title,
            tmdbId = item.tmdbId ?: 0,
            mediaType = if (item.isTv) "tv" else "movie",
            year = item.year,
            season = item.season,
            episode = item.episode,
            hash = item.streamHash.ifBlank { null },
            posterUrl = item.posterUrl,
            overview = item.overview
        )
    }

    private fun beginStream(
        title: String,
        tmdbId: Int,
        mediaType: String,
        year: Int?,
        season: Int?,
        episode: Int?,
        hash: String?,
        posterUrl: String,
        overview: String,
        magnet: String? = null,
        torrentUrl: String? = null
    ) {
        playbackMeta = PlaybackMeta(
            title = title, tmdbId = tmdbId, mediaType = mediaType,
            year = year, season = season, episode = episode
        )
        _streamMessage.value = ""
        _streamCandidates.value = null
        _streamCandidatesLoading.value = false
        _streamPlayback.value = null
        resetStreamFallbacks()
        _streamStatus.value = StreamStatus(
            title = title,
            state = "starting",
            detail = if (hash != null) "Connecting to the existing download…"
            else "Finding a source…"
        )
        streamJob?.cancel()
        streamJob = viewModelScope.launch(Dispatchers.IO) {
            val settings = preferences.settings.first()
            try {
                var status = StreamClient.start(
                    settings = settings,
                    title = title,
                    tmdbId = tmdbId,
                    mediaType = mediaType,
                    year = year,
                    season = season,
                    episode = episode,
                    hash = hash,
                    magnet = magnet,
                    torrentUrl = torrentUrl
                )
                _streamStatus.value = status
                while (isActive && status.id.isNotBlank() &&
                    !status.ready && !status.failed && !status.finished
                ) {
                    delay(500)
                    status = StreamClient.status(settings, status.id)
                    _streamStatus.value = status
                }
                if (status.ready) {
                    _streamPlayback.value = StreamPlayback(
                        sessionId = status.id,
                        title = status.title.ifBlank { title },
                        url = StreamClient.absoluteUrl(settings, status.path),
                        fileName = status.path.substringAfterLast('/'),
                        posterUrl = posterUrl,
                        overview = overview,
                        tmdbId = tmdbId,
                        mediaType = mediaType,
                        sizeBytes = status.size,
                        sourceLabel = status.label.ifBlank {
                            if (status.kind == "library") "Library file · saved on phone"
                            else "Magnet stream · temporary"
                        }
                    )
                } else if (status.failed) {
                    _streamMessage.value = status.detail.ifBlank {
                        "No streamable source found for \u201c$title\u201d."
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _streamMessage.value = "Play now failed: ${e.message}"
            } finally {
                if (!isActive) _streamStatus.value = null
            }
        }
    }

    /** Abandons a buffering stream (nothing was played) and frees host disk. */
    fun cancelStream() {
        streamJob?.cancel()
        streamJob = null
        val id = _streamStatus.value?.id.orEmpty()
        _streamStatus.value = null
        _streamPlayback.value = null
        resetStreamFallbacks()
        if (id.isNotBlank()) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching {
                    StreamClient.stop(preferences.settings.first(), id)
                }
            }
        }
    }

    /** Ends playback: removes the temporary torrent + data on the host. */
    fun endStream() {
        streamJob?.cancel()
        streamJob = null
        val sessionId = _streamPlayback.value?.sessionId
            ?: _streamStatus.value?.id.orEmpty()
        _streamPlayback.value = null
        _streamStatus.value = null
        resetStreamFallbacks()
        if (sessionId.isNotBlank()) {
            viewModelScope.launch(Dispatchers.IO) {
                runCatching {
                    StreamClient.stop(preferences.settings.first(), sessionId)
                }
            }
        }
    }

    /** One sync attempt. Returns the indexed count; throws on failure. */
    private suspend fun performSync(
        settings: ServerSettings,
        mirrorForHosting: Boolean,
        persist: Boolean = true
    ): Int {
        // Probe trials pass persist=false: a probe that merely answers
        // must not overwrite the saved library destination (that made
        // sync flip back to this device's own Direct/loopback folder).
        if (persist) preferences.save(settings, mirrorForHosting = mirrorForHosting)
        val count = repository.syncVirtualFolder(
            serverUrl = settings.serverUrl,
            username = settings.username,
            password = settings.password,
            tmdbApiKey = settings.tmdbApiKey,
            onProgress = { _syncStatus.value = it }
        )
        _syncStatus.value = "Done - indexed $count file(s) from ${settings.serverUrl}"
        return count
    }

    fun syncVirtualFolder(settings: ServerSettings, mirrorForHosting: Boolean = true) {
        if (_isSyncing.value) return
        viewModelScope.launch {
            _isSyncing.value = true
            try {
                performSync(settings, mirrorForHosting)
                // Enrich library items missing posters/TMDB IDs via TMDB search
                viewModelScope.launch(Dispatchers.IO) {
                    enrichMissingPosters(settings)
                }
            } catch (e: Exception) {
                _syncStatus.value = "Sync failed: ${e.message}"
            } finally {
                _isSyncing.value = false
            }
        }
    }

    /** Search TMDB for library items missing posterUrl or tmdbId and fill them in. */
    private suspend fun enrichMissingPosters(settings: ServerSettings) {
        val key = settings.tmdbApiKey.trim()
        if (key.isBlank()) return
        val items = database.mediaItemDao().getAll()
        val missing = items.filter { it.posterUrl.isBlank() || it.tmdbId == null || it.tmdbId == 0 }
        for (item in missing) {
            try {
                val title = item.title.trim()
                if (title.isBlank()) continue
                val year = item.year
                val hits = runCatching {
                    if (item.isTv) TmdbClient.api.searchTv(key, title).results
                    else TmdbClient.api.searchMovies(key, title, year = year).results
                }.getOrNull().orEmpty()
                val exact = hits.firstOrNull {
                    val hitTitle = if (item.isTv) it.name ?: "" else it.title ?: ""
                    hitTitle.equals(title, ignoreCase = true) &&
                        (year == null || (if (item.isTv) it.firstAirDate else it.releaseDate)?.startsWith(year.toString()) == true)
                }
                val hit = exact ?: hits.firstOrNull()
                if (hit == null) continue
                val tmdbId = hit.id
                val posterPath = if (item.isTv) hit.posterPath ?: hit.backdropPath else hit.posterPath
                val backdropPath = if (item.isTv) hit.backdropPath else hit.backdropPath
                val updated = item.copy(
                    tmdbId = tmdbId,
                    posterUrl = posterPath?.ifBlank { item.posterUrl } ?: item.posterUrl,
                    backdropUrl = backdropPath?.ifBlank { item.backdropUrl } ?: item.backdropUrl,
                    overview = item.overview.ifBlank { hit.overview ?: "" },
                    rating = if (item.rating == 0f) hit.voteAverage else item.rating
                )
                database.mediaItemDao().update(updated)
            } catch (e: Exception) {
                // Skip items that fail to enrich
            }
        }
    }

    /**
     * Zero-setup sync, called on every app launch (and by the periodic
     * refresh). Self-healing:
     *  - Saved settings sync first. If that fails - or returns no videos
     *    while the library previously had some (stale IP after a DHCP
     *    change, rotated token after a phone-app reinstall) - it falls
     *    back to mDNS discovery instead of failing forever.
     *  - When discovery finds nothing, known LAN fallbacks are probed
     *    directly: the phone's Termux server on port 8000 (both its saved
     *    address and the Wi-Fi Direct/SiFi address 192.168.49.1). A TV on
     *    a SiFi-only link has no mDNS, so this is what keeps it syncing.
     *  - With no saved URL/credentials yet, discovery runs first; with
     *    nothing discovered it falls back to this device's own built-in
     *    server at 127.0.0.1 using its current credentials.
     * Discovery is throttled to once per 5 minutes so a dead server
     * doesn't spam mDNS from the every-minute refresh.
     */
    /** True when [url]'s host is this device itself (loopback or one of
     *  its own site-local addresses, incl. the Wi-Fi Direct host address
     *  192.168.49.1 while hosting). */
    private fun isSelfServerUrl(url: String): Boolean {
        val host = runCatching { java.net.URI(url).host }.getOrNull() ?: return false
        return host in MediaServerService.ownIpv4Hosts()
    }

    fun autoSetupAndSync() {
        if (_isSyncing.value) return
        viewModelScope.launch(Dispatchers.IO) {
            _isSyncing.value = true
            try {
                val saved = preferences.settings.first()
                checkForUpdates()
                val needsDiscovery = saved.serverUrl.isBlank() || saved.username.isBlank()
                val libraryBases = listOf(
                    FlameServer.DEBIAN_HOTSPOT_BASE,
                    FlameServer.libraryBase(appContext),
                )
                // Point straight at this Debian library machine: a saved URL
                // on another host (stale IP or the phone's direct/LAN link)
                // must not keep winning when the library host answers.
                if (!needsDiscovery && saved.serverUrl.trimEnd('/') !in libraryBases) {
                    for (probe in libraryBases) {
                        val trial = saved.copy(serverUrl = probe)
                        val result = runCatching {
                            performSync(trial, mirrorForHosting = false, persist = false)
                        }
                        if (result.isSuccess && result.getOrDefault(0) > 0) {
                            preferences.save(trial, mirrorForHosting = false)
                            _syncStatus.value = "Connected via $probe"
                            return@launch
                        }
                    }
                }
                var savedFailure: String? = null
                if (!needsDiscovery) {
                    savedFailure = try {
                        val count = performSync(saved, mirrorForHosting = false)
                        if (count > 0 || allItems.value.isEmpty()) null
                        else "server returned no videos"
                    } catch (e: Exception) {
                        e.message ?: "sync error"
                    }
                    if (savedFailure == null && !isSelfServerUrl(saved.serverUrl)) return@launch
                    // Saved sync worked but points at THIS device (its own
                    // Termux/embedded folder, e.g. loopback or the Wi-Fi
                    // Direct 192.168.49.1 address): still check mDNS for a
                    // LAN library host with the full folder, and switch
                    // to it when one answers (below).
                    _syncStatus.value = if (savedFailure == null) {
                        "Syncing from this device - checking for LAN library server…"
                    } else {
                        "Saved server not responding - rediscovering…"
                    }
                }
                val now = System.currentTimeMillis()
                if (now - lastDiscoveryAt >= 5 * 60_000L) {
                    lastDiscoveryAt = now
                    val found = ServiceDiscovery.discover(getApplication())
                    if (found != null && !isSelfServerUrl(found.url)) {
                        // Canonical prewired port: discovery advertises the
                        // host's embedded server (:8100); clients always use
                        // the unified :8000 server on that same host.
                        val found = found.copy(url = FlameServer.normalize(found.url))
                        // Token from mDNS TXT when the host uses one; when
                        // it doesn't (explicit host password) keep whatever
                        // credentials the user saved - they may need to add
                        // the host password in Server Setup > Advanced.
                        val withServer = if (found.password.isNotBlank()) {
                            saved.copy(
                                serverUrl = found.url,
                                username = found.username,
                                password = found.password
                            )
                        } else {
                            saved.copy(serverUrl = found.url)
                        }
                        _syncStatus.value = "Auto-discovered FlameTV server at ${found.url}"
                        val ok = runCatching { performSync(withServer, mirrorForHosting = false) }
                            .onFailure { _syncStatus.value = "Sync failed: ${it.message}" }
                            .isSuccess
                        if (ok) return@launch
                    }
                }
                // Direct fallbacks (no mDNS needed): the Debian library host
                // straight away - hotspot AP (192.168.50.1:8000) then LAN
                // address (192.168.12.209:8000) - before the phone's bases
                // (direct link 192.168.49.1 / home LAN 192.168.254.211),
                // plus the saved host on the canonical port. Nothing to type.
                val savedHost = runCatching { java.net.URI(saved.serverUrl).host }.getOrNull()
                val probes = buildList {
                    add(FlameServer.DEBIAN_HOTSPOT_BASE) // Debian hotspot (ap0)
                    add(FlameServer.libraryBase(appContext)) // Debian LAN library host (full folder)
                    add(FlameServer.DIRECT_BASE)
                    add(FlameServer.LAN_BASE)
                    add(FlameServer.LOOPBACK_BASE) // loopback probe: server may only bind 127.0.0.1:8000
                    // Site-local addresses the device actually sees:
                    // the server may be bound to any of them (e.g. a
                    // Debian/Termux host on the same LAN). Probe both
                    // ports: :8000 (Termux server) and :8100 (embedded
                    // server) so embedded streaming works without Termux.
                    for (base in MediaServerService.pickProbeBases(FlameServer.PORT)) {
                        add(base) // :8000 (Termux/Debian server)
                    }
                    for (base in MediaServerService.pickProbeBases(MediaServerService.PORT)) {
                        add(base) // :8100 (embedded server)
                    }
                    if (!savedHost.isNullOrBlank() &&
                        savedHost != "127.0.0.1" && savedHost != "localhost"
                    ) {
                        add(FlameServer.baseForHost(savedHost))
                    }
                }.distinct()
                    .filter { it.trimEnd('/') != saved.serverUrl.trimEnd('/') }
                    // Never trial this device's own servers as a
                    // "fallback": on the phone that re-selects its own
                    // small Termux folder (192.168.49.1/loopback/LAN IP)
                    // and flips the library destination back to it.
                    .filter { !isSelfServerUrl(it) }
                for (probe in probes) {
                    val trial = saved.copy(serverUrl = probe)
                    val result = runCatching {
                        performSync(trial, mirrorForHosting = false, persist = false)
                    }
                    if (result.isSuccess && result.getOrDefault(0) > 0) {
                        // Only the winning probe becomes the destination.
                        preferences.save(trial, mirrorForHosting = false)
                        _syncStatus.value = "Connected via $probe"
                        return@launch
                    }
                }
                val ownUrl = "http://127.0.0.1:${MediaServerService.PORT}"
                if (saved.serverUrl.isBlank() || savedHost.isNullOrBlank() ||
                    savedHost == "127.0.0.1" || savedHost == "localhost"
                ) {
                    // No other server answered (or we saved our own
                    // loopback but its token rotated): use this device's
                    // built-in server with its CURRENT credentials.
                    val own = ServerAuth.credentials(getApplication())
                    val withOwn = saved.copy(
                        serverUrl = ownUrl,
                        username = own.first,
                        password = own.second
                    )
                    runCatching { performSync(withOwn, mirrorForHosting = false) }
                        .onFailure { _syncStatus.value = "Sync failed: ${it.message}" }
                    return@launch
                }
                if (savedFailure != null) {
                    _syncStatus.value = "Sync failed: $savedFailure " +
                        "(no library server answered - is the phone server running?)"
                    return@launch
                }
                // URL saved, no credentials yet, nothing discovered
                // (e.g. the Termux fallback server on port 8000): sync as saved.
                runCatching { performSync(saved, mirrorForHosting = false) }
                    .onFailure { _syncStatus.value = "Sync failed: ${it.message}" }
                // Auto-predownload any newer LAN-mirror release in the
                // background so the user can install on open.
                maybePredownloadUpdate()
            } finally {
                _isSyncing.value = false
            }
        }
    }

    /** Auto-download any newer LAN-mirror release in the background so the
     *  user can install immediately on open. Called from autoSetupAndSync
     *  and from checkForUpdates. */
    private fun maybePredownloadUpdate() {
        viewModelScope.launch(Dispatchers.IO) {
            predownloadUpdate()
        }
    }

    /**
     * Checks GitHub Releases for a newer FlameTV than the installed version.
     * Automatic calls are throttled to once per minute (per process).
     * Mirror checks are one tiny local GET (no DNS/internet needed), so
     * a release landing in the phone mirror reaches TVs within a
     * minute of the next check instead of hours later; GitHub is only
     * consulted when the mirror has nothing newer. Manual calls from
     * Server Setup force a fresh check.
     */
    fun checkForUpdates(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastUpdateCheckAt < 60 * 1000L) return
        lastUpdateCheckAt = now
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val app = getApplication<Application>()
                val current = app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: ""
                // LAN mirror first: the phone server's manifest is IP-based
                // (no DNS/internet), so checks work even when this device's
                // DNS is broken. GitHub is only consulted when the mirror
                // is absent or not newer than what's installed.
                val savedUrl = runCatching { preferences.settings.first().serverUrl }
                    .getOrDefault("")
                val lanBases = buildList {
                    if (savedUrl.isNotBlank()) add(savedUrl)
                    // Prewired bases: updates work over LAN or direct link
                    // even with a blank/stale saved URL - no DNS needed.
                    addAll(FlameServer.prewiredBases(appContext))
                }.distinct()
                var info = UpdateChecker.fetchLanRelease(lanBases)
                if (info == null || !UpdateChecker.isNewer(info.tagName, current)) {
                    val gh = runCatching { UpdateChecker.fetchLatest() }.getOrNull()
                    if (gh != null && (info == null || UpdateChecker.isNewer(gh.tagName, info.tagName))) {
                        info = gh
                    }
                }
                if (info != null && UpdateChecker.isNewer(info.tagName, current)) {
                    _latestRelease.value = info
                    _updateStatus.value = "Update ${info.tagName} is available."
                    // Predownload the LAN-mirror APK in the background so it
                    // is ready to install with one tap (no re-download wait).
                    if (info.fromLanMirror) predownloadUpdate()
                } else if (force) {
                    _updateStatus.value = "FlameTV is up to date (installed version $current)."
                }
            } catch (e: Exception) {
                if (force) {
                    _updateStatus.value = if (e.message?.contains("Unable to resolve host") == true) {
                        "Update check failed: couldn't resolve the update server (DNS). " +
                            "When the phone server is on, updates are found over LAN automatically."
                    } else {
                        "Update check failed: ${e.message}"
                    }
                }
            }
        }
    }

    /** Downloads the update APK in the background, then opens the installer. */
    fun downloadAndInstallUpdate(release: ReleaseInfo) {
        val app = getApplication<Application>()
        if (!UpdateChecker.canInstall(app)) {
            _updateStatus.value = "Allow installs for FlameTV in system Settings, then tap Update again."
            UpdateChecker.openInstallPermissionSettings(app)
            return
        }
        viewModelScope.launch(Dispatchers.IO) {
            _updateProgress.value = 0f
            _updateNeedsReinstall.value = false
            try {
                // Fast path first: the same APK mirrored on the phone's
                // LAN server (:8000) downloads at local speed instead of
                // crawling in from GitHub over the WAN/VPN. Fallback to
                // GitHub is built into downloadApk.
                val savedUrl = runCatching { preferences.settings.first().serverUrl }
                    .getOrDefault("")
                val lanBases = buildList {
                    if (savedUrl.isNotBlank()) add(savedUrl)
                    // Prewired bases: updates work over LAN or direct link
                    // even with a blank/stale saved URL - no DNS needed.
                    addAll(FlameServer.prewiredBases(appContext))
                }.distinct()
                val apk = UpdateChecker.downloadApk(app, release, lanBases) { p ->
                    _updateProgress.value = p
                }
                _updateProgress.value = null
                if (!UpdateChecker.hasMatchingSigner(app, apk)) {
                    // Older FlameTV builds were signed with one-off CI keys,
                    // so Android cannot install over them. This is a one-time
                    // step: after the new key is installed, every later
                    // update installs in place automatically. Keep the dialog
                    // open so the explanation is actually read.
                    _updateNeedsReinstall.value = true
                    _updateStatus.value =
                        "One-time step: this update switches FlameTV to its permanent " +
                            "signing key. Uninstall the old FlameTV, then install the new " +
                            "APK from ${app.getString(com.flametv.R.string.app_name)}'s " +
                            "download page (http://<phone-ip>:8000/download) or GitHub " +
                            "Releases. All updates after that install in place."
                    return@launch
                }
                // Keep the phone's library mirror current: TVs on LAN/direct
                // link discover updates from THIS folder's FlameTV.apk +
                // manifest, so replace it with the just-verified APK
                // (same signer checked above). Best-effort: a TV install
                // must never depend on the phone having write access here.
                if (DeviceRole.canManageDownloads(app)) {
                    runCatching {
                        val mirror = mirrorApkFile()
                        if (mirror.parentFile?.isDirectory == true) {
                            apk.copyTo(mirror, overwrite = true)
                        }
                    }
                }
                _updateStatus.value = "Downloaded ${release.tagName} - confirm Install to finish updating."
                UpdateChecker.install(app, apk)
            } catch (e: Exception) {
                _updateProgress.value = null
                _updateStatus.value = "Update download failed: ${e.message}"
            }
        }
    }

    /** Background predownload of a newer LAN-mirror release: fetches the
     *  LAN mirror manifest itself (so it does not depend on a prior
     *  checkForUpdates call having completed), downloads the APK into
     *  cache so the user can install it immediately with one tap, and
     *  publishes _latestRelease so the update dialog shows. Runs only
     *  when a newer mirror release exists, nothing is already
     *  downloading, and the device can install packages. Safe to call
     *  from every launch/resume. */
    fun predownloadUpdate() {
        val app = getApplication<Application>()
        if (!UpdateChecker.canInstall(app)) return
        if (_updateProgress.value != null) return
        viewModelScope.launch(Dispatchers.IO) {
            val current = app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: ""
            val savedUrl = runCatching { preferences.settings.first().serverUrl }
                .getOrDefault("")
            val lanBases = buildList {
                if (savedUrl.isNotBlank()) add(savedUrl)
                addAll(FlameServer.prewiredBases(appContext))
            }.distinct()
            val info = UpdateChecker.fetchLanRelease(lanBases) ?: return@launch
            if (!UpdateChecker.isNewer(info.tagName, current)) return@launch
            _latestRelease.value = info
            _updateStatus.value = "Update ${info.tagName} is available."
            _updateProgress.value = 0f
            try {
                val apk = UpdateChecker.downloadApk(app, info, lanBases) { p ->
                    _updateProgress.value = p
                }
                _updateProgress.value = null
                if (!UpdateChecker.hasMatchingSigner(app, apk)) {
                    _updateNeedsReinstall.value = true
                    _updateStatus.value =
                        "Downloaded ${info.tagName} - one-time signer switch, see Server Setup."
                    return@launch
                }
                if (DeviceRole.canManageDownloads(app)) {
                    runCatching {
                        val mirror = mirrorApkFile()
                        if (mirror.parentFile?.isDirectory == true) {
                            apk.copyTo(mirror, overwrite = true)
                        }
                    }
                }
                _updateStatus.value = "Downloaded ${info.tagName} - tap Install to update."
            } catch (e: Exception) {
                _updateProgress.value = null
                _updateStatus.value = "Update predownload failed: ${e.message}"
            }
        }
    }

    fun saveProgress(id: Int, positionMs: Long, durationMs: Long) {
        viewModelScope.launch { repository.saveProgress(id, positionMs, durationMs) }
    }

    suspend fun getTorboxPosition(url: String): Long {
        val ref = torboxRefFromUrl(url) ?: return 0L
        return TorboxPositionStore.get(getApplication(), ref.torrentId, ref.fileId)
    }

    fun saveTorboxPosition(url: String, positionMs: Long, durationMs: Long) {
        val ref = torboxRefFromUrl(url) ?: return
        viewModelScope.launch {
            TorboxPositionStore.save(
                getApplication(), ref.torrentId, ref.fileId, positionMs, durationMs
            )
        }
    }

    suspend fun getById(id: Int): MediaItemEntity? = repository.getById(id)

    /** The LAN/direct-link mirror file the phone server (:8000) serves to
     *  TVs as /FlameTV.apk; its version/sha/size manifest is what TVs check. */
    private fun mirrorApkFile() = File("/storage/emulated/0/FlameTV/FlameTV.apk")

    /**
     * Repoint the TV mirror at the APK this phone is running. The in-app
     * updater already copies freshly downloaded APKs here, but an APK
     * installed any other way (adb/sideload) leaves the mirror serving the
     * previous release - so a forced TV update would "succeed" while
     * containing nothing new. The installed APK's sourceDir is always
     * readable by the app itself, so no download is needed. Returns true
     * when the mirror now byte-matches the installed APK. Call from IO.
     */
    private fun syncMirrorFromInstalledApk(): Boolean {
        val app = getApplication<Application>()
        if (!DeviceRole.canManageDownloads(app)) return false
        val src = runCatching {
            File(app.packageManager.getApplicationInfo(app.packageName, 0).sourceDir)
        }.getOrNull() ?: return false
        if (!src.isFile) return false
        val mirror = mirrorApkFile()
        if (mirror.parentFile?.isDirectory != true) return false
        return runCatching {
            val installedVersion =
                app.packageManager.getPackageInfo(app.packageName, 0).versionName
            val mirroredVersion = if (mirror.isFile) {
                app.packageManager.getPackageArchiveInfo(mirror.absolutePath, 0)?.versionName
            } else {
                null
            }
            if (mirroredVersion != installedVersion || mirror.length() != src.length()) {
                src.copyTo(mirror, overwrite = true)
            }
            mirror.length() == src.length()
        }.getOrDefault(false)
    }

    /** Phone: refresh the TV mirror from the installed APK, then broadcast
     *  a force-update signal over the Wi-Fi Direct link so the TV downloads
     *  that same APK from the mirror immediately (instead of waiting for
     *  its scheduled check - and finding a stale mirror). Requires being
     *  the group owner; DirectLink validates that. */
    fun forceUpdateTv() {
        val app = getApplication<Application>()
        viewModelScope.launch(Dispatchers.IO) {
            val synced = syncMirrorFromInstalledApk()
            DirectLink.forceUpdate(app)
            _updateStatus.value = if (synced) {
                "TV mirror now holds the installed APK; force-update signal sent to the TV."
            } else {
                "Force-update signal sent, but the TV mirror could not be refreshed - " +
                    "the TV will only update if the mirror already holds a newer APK."
            }
        }
    }

    /** TV: once the direct link is formed, start a UDP listener that
     *  forces an update check whenever the phone broadcasts, and
     *  receives cast commands + remote-control ops from the phone. */
    private var udpUpdateListenerThread: Thread? = null
    private val _castCommand = MutableStateFlow<String?>(null)
    val castCommand: StateFlow<String?> = _castCommand

    /** One remote-control op from the phone (play/pause/seek) - consumed
     *  by the active PlayerScreen when it observes a new one. */
    data class RemoteCtl(
        val op: String,
        /** Absolute seek target in ms (op="seek"), else 0. */
        val ms: Long = 0L
    )
    private val _remoteCtl = MutableStateFlow<RemoteCtl?>(null)
    val remoteCtl: StateFlow<RemoteCtl?> = _remoteCtl

    /** Phone/remote bridge sends a control op to the active player. */
    fun sendRemoteCtl(op: String, ms: Long = 0L) {
        _remoteCtl.value = RemoteCtl(op, ms)
    }

    private fun startForceUpdateListener(app: Context) {
        // Idempotent: only one listener at a time
        udpUpdateListenerThread?.interrupt()
        udpUpdateListenerThread = null
        udpUpdateListenerThread = Thread {
            val socket = DatagramSocket(DirectLink.UDP_PORT)
            val buffer = ByteArray(1024)
            while (!Thread.currentThread().isInterrupted) {
                try {
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val payload = String(packet.data, 0, packet.length, StandardCharsets.UTF_8).trim()
                    if (payload == DirectLink.UPDATE_CHECK_MSG) {
                        viewModelScope.launch(Dispatchers.Main) {
                            checkForUpdates(force = true)
                        }
                    } else if (payload.startsWith("{")) {
                        // Cast command or remote-control op (JSON).
                        try {
                            val json = JSONObject(payload)
                            val cmd = json.optString("cmd")
                            when (cmd) {
                                "cast" -> viewModelScope.launch {
                                    _castCommand.value = payload
                                }
                                "ctl" -> {
                                    val op = json.optString("op")
                                    if (op.isNotBlank()) {
                                        val ms = json.optLong("ms", 0L)
                                        viewModelScope.launch {
                                            _remoteCtl.value = RemoteCtl(op, ms)
                                        }
                                    }
                                }
                            }
                        } catch (e: Exception) {
                            // not JSON - ignore
                        }
                    }
                } catch (e: Exception) {
                    break // socket closed
                }
            }
        }
        udpUpdateListenerThread?.isDaemon = true
        udpUpdateListenerThread?.start()
    }
}

/** Episodes of one show, numerically sorted - the grouping used by TV-detail
 *  + Next Episode. Matching uses the show's TMDB id when present and falls
 *  back to the normalized title, so an un-enriched duplicate row of the same
 *  series is still found instead of showing a half-empty episode list.
 *  Duplicate rows for the same episode (same file indexed twice) collapse to
 *  the enriched row. */
fun episodesForShow(items: List<MediaItemEntity>, anchor: MediaItemEntity): List<MediaItemEntity> {
    val shows = items.filter { it.isTv }
    val anchorNorm = normalizeShowTitle(anchor.title)
    val matches = shows.filter { row ->
        if (anchor.tmdbId != null) {
            row.tmdbId == anchor.tmdbId ||
                (row.tmdbId == null && normalizeShowTitle(row.title) == anchorNorm)
        } else {
            // Anchor wasn't enriched: every row with the same title belongs
            // here, including enriched rows, so the details page is complete.
            normalizeShowTitle(row.title) == anchorNorm
        }
    }.sortedWith(
        compareBy<MediaItemEntity> { it.tmdbId == null }
            .thenBy { it.season ?: 0 }
            .thenBy { it.episode ?: 0 }
    )
    val seen = mutableSetOf<String>()
    return matches.filter { seen.add("${it.season ?: 0}:${it.episode ?: 0}") }
}

fun nextEpisodeAfter(items: List<MediaItemEntity>, current: MediaItemEntity): MediaItemEntity? {
    val eps = episodesForShow(items, current)
    val idx = eps.indexOfFirst { it.id == current.id }
    return eps.getOrNull(idx + 1)
}

/** TorBox cloud items have id 0 and no Room row; key their progress by the
 *  torrent/file ids embedded in the playback URL. */
data class TorboxRef(val torrentId: Int, val fileId: Int)

fun torboxRefFromUrl(url: String): TorboxRef? {
    if (!url.contains("api.torbox.app", ignoreCase = true)) return null
    val tid = Regex("""[?&]torrent_id=(\d+)""").find(url)
        ?.groupValues?.get(1)?.toIntOrNull() ?: return null
    val fid = Regex("""[?&]file_id=(\d+)""").find(url)
        ?.groupValues?.get(1)?.toIntOrNull() ?: -1
    return TorboxRef(tid, fid)
}

/** Next episode of the same show in the TorBox cloud, or null. */
fun nextTorboxEpisode(
    currentUrl: String,
    items: List<TorBoxClient.TorBoxItem>
): TorBoxClient.TorBoxItem? {
    val ref = torboxRefFromUrl(currentUrl) ?: return null
    val current = items.firstOrNull {
        it.id == ref.torrentId && it.files.any { f -> f.id == ref.fileId }
    } ?: return null
    if (current.showTitle.isBlank()) return null
    fun ep(tb: TorBoxClient.TorBoxItem): Pair<Int, Int>? {
        val m = Regex("""S(\d{1,2})E(\d{1,2})""", RegexOption.IGNORE_CASE)
            .find(tb.name)
            ?: Regex("""S(\d{1,2})E(\d{1,2})""", RegexOption.IGNORE_CASE)
                .find(tb.displayTitle)
        return m?.let {
            (it.groupValues[1].toIntOrNull() ?: 0) to (it.groupValues[2].toIntOrNull() ?: 0)
        }
    }
    val cur = ep(current) ?: return null
    val sameShow = items.filter {
        it.showTitle.equals(current.showTitle, ignoreCase = true) ||
            normalizeShowTitle(it.showTitle) == normalizeShowTitle(current.showTitle)
    }
    // Kotlin's Pair is not Comparable, so rank (season, episode) as an int.
    val curKey = cur.first * 1000 + cur.second
    return sameShow.mapNotNull { tb -> ep(tb)?.let { tb to it } }
        .filter { it.second.first * 1000 + it.second.second > curKey }
        .minByOrNull { it.second.first * 1000 + it.second.second }?.first
}

/**
 * The episode a show's main Play button should target:
 *  1. the most recently played episode still in progress (resume it
 *     at its last known position), else
 *  2. the first episode in season/episode order not yet finished
 *     (so finishing S01E05 continues with S01E06, not a replay of
 *     E05 from its closing seconds), else
 *  3. the first episode (every episode finished - play again).
 */
fun continueEpisodeForShow(episodes: List<MediaItemEntity>): MediaItemEntity? {
    if (episodes.isEmpty()) return null
    val sorted = episodes.sortedWith(compareBy({ it.season ?: 0 }, { it.episode ?: 0 }))
    return sorted.filter { it.isInProgress }.maxByOrNull { it.lastPlayedAt }
        ?: sorted.firstOrNull { !it.isFinished }
        ?: sorted.first()
}

/** "mm:ss" under an hour, "h:mm:ss" above - for resume/remaining labels. */
fun formatWatchTime(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / 1000L)
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

/** Title used to match rows when one copy of a show never received TMDB
 *  enrichment: drops a trailing year/qualifier so "Breaking Bad" and
 *  "Breaking Bad (2008)" compare equal. */
private fun normalizeShowTitle(raw: String): String =
    raw.replace(Regex("""\s*[\(\[]\s*(?:19|20)\d{2}\s*[\)\]]\s*$"""), "")
        .replace(Regex("""\s+"""), " ")
        .trim()
        .lowercase()

/**
 * One representative (first episode) per show - for the TV Shows rail /
 * search results. Each show appears once in the library rail; click it to see
 * all episodes on the details page.
 *
 * Rows are grouped by TMDB id when enriched. A row that never got enrichment
 * still joins the enriched show with the same title, and duplicate rows for
 * the same show (e.g. an old sync from another host) never produce a second
 * card. The representative prefers an enriched row, then the first episode.
 */
fun groupedShows(items: List<MediaItemEntity>): List<MediaItemEntity> {
    val shows = items.filter { it.isTv }
    val enriched = shows.filter { it.tmdbId != null }.groupBy { it.tmdbId }
    val groups = LinkedHashMap<String, MutableList<MediaItemEntity>>()
    enriched.forEach { (id, rows) -> groups["tmdb:$id"] = rows.toMutableList() }
    shows.filter { it.tmdbId == null }.forEach { row ->
        val norm = normalizeShowTitle(row.title)
        val targetId = enriched.entries.firstOrNull { entry ->
            normalizeShowTitle(entry.value.first().title) == norm
        }?.key
        val key = if (targetId != null) "tmdb:$targetId" else "title:$norm"
        groups.getOrPut(key) { mutableListOf() }.add(row)
    }
    return groups.values
        .map { rows ->
            rows.sortedWith(
                compareBy<MediaItemEntity> { it.tmdbId == null }
                    .thenBy { it.season ?: 0 }
            .thenBy { it.episode ?: 0 }
            ).first()
        }
        .sortedBy { it.title.lowercase() }
}

/** One card per distinct movie: rows sharing a TMDB id (or a title+year when
 *  un-enriched) collapse, so duplicate rows from re-syncs across hosts don't
 *  show copies in the Movies tab. */
fun distinctMovies(items: List<MediaItemEntity>): List<MediaItemEntity> {
    val movies = items.filter { !it.isTv }
    val enriched = movies.filter { it.tmdbId != null }.groupBy { it.tmdbId }
    val groups = LinkedHashMap<String, MutableList<MediaItemEntity>>()
    enriched.forEach { (id, rows) -> groups["tmdb:$id"] = rows.toMutableList() }
    movies.filter { it.tmdbId == null }.forEach { row ->
        val norm = normalizeShowTitle(row.title)
        val year = row.year ?: 0
        val target = enriched.entries.firstOrNull { entry ->
            normalizeShowTitle(entry.value.first().title) == norm &&
                (entry.value.first().year ?: 0) == year
        }
        val key = if (target != null) "tmdb:${target.key}" else "title:$norm@$year"
        groups.getOrPut(key) { mutableListOf() }.add(row)
    }
    return groups.values
        .map { rows ->
            rows.sortedWith(
                compareBy<MediaItemEntity> { it.tmdbId == null }.thenBy { it.addedAt }
            ).first()
        }
        .sortedBy { it.title.lowercase() }
}

/** One horizontal Discover row: TMDB results plus the media type to queue. */
data class DiscoverRow(
    val title: String,
    val mediaType: String,
    val items: List<TmdbItem>
)

/** One configured Stremio/streaming source reported by GET /api/addons. */
data class AddonSource(
    val id: String,
    val name: String,
    val enabled: Boolean = true,
    val health: String = "healthy",
    val latencyMs: Int = 0,
    val lastError: String = ""
)

/** Active library-player source selected from the unified candidate list. */
data class ActivePlaybackSource(
    val url: String,
    val fileName: String,
    val headers: Map<String, String> = emptyMap(),
    val mime: String? = null,
    val subtitles: List<Map<String, String>> = emptyList(),
    val sourceLabel: String = "",
    val kind: com.flametv.player.StreamCandidate.Kind =
        com.flametv.player.StreamCandidate.Kind.LIBRARY,
    val sessionId: String = ""
)

/** An in-flight "Play now" session handed from Discover to the player.
 *  Deliberately not a Room row: the stream must never appear in the
 *  persistent library or be touched by deleteMissing. */
data class StreamPlayback(
    val sessionId: String,
    val title: String,
    val url: String,
    val fileName: String,
    val posterUrl: String,
    val overview: String,
    val tmdbId: Int,
    val mediaType: String,
    val sizeBytes: Long,
    /** Stream-type label: magnet (temporary) vs library (saved file) vs internet. */
    val sourceLabel: String = "",
    /** Extra HTTP request headers for external internet streams
     *  (Referer, User-Agent, Authorization, Cookie from /api/resolve). */
    val headers: Map<String, String> = emptyMap(),
    /** Side-loaded subtitle tracks (url/label/language maps) for
     *  external internet streams returned by /api/resolve. */
    val subtitles: List<Map<String, String>> = emptyList(),
    /** Optional explicit MIME type for a selected source (override for the
     *  player's filename-based guess; null = derive from filename/URL). */
    val mime: String? = null,
    /** True when this is a /api/resolve internet stream (multiple
     *  candidates, auto-fallback + PlayerScreen source picker). */
    val isInternet: Boolean = false
) {
    fun toMediaItem(): MediaItemEntity = MediaItemEntity(
        id = -(kotlin.math.abs(tmdbId).coerceAtLeast(1)),
        url = url,
        fileName = fileName,
        title = title,
        tmdbId = tmdbId.takeIf { it != 0 },
        overview = overview,
        posterUrl = posterUrl,
        isTv = mediaType == "tv",
        addedAt = 0L
    )
}

/** Case/punctuation-insensitive title key used to match a TMDB result to a
 *  file that is already in the library. */
fun normalizedTitle(value: String): String =
    value.lowercase().replace(Regex("[^a-z0-9]+"), " ").trim()
