package com.flametv.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import com.flametv.server.DirectLink
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import coil.compose.AsyncImage
import com.flametv.automation.DeviceRole
import com.flametv.automation.DownloadRequest
import com.flametv.automation.DownloadRequests
import com.flametv.data.database.MediaItemEntity
import com.flametv.data.network.StreamStatus
import com.flametv.data.network.TmdbEpisode
import com.flametv.data.network.TmdbItem
import com.flametv.data.network.TorBoxClient
import com.flametv.data.network.TmdbSeason
import com.flametv.ui.DiscoverRow
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.component.SectionTitle
import com.flametv.ui.component.TvFocusCard
import com.flametv.ui.isCompactWidth
import com.flametv.ui.normalizedTitle
import com.flametv.ui.pagePadding
import com.flametv.ui.tvActivate
import com.flametv.ui.theme.BackgroundBlack
import com.flametv.ui.theme.FlameRed
import com.flametv.ui.theme.SurfaceDark
import com.flametv.ui.theme.SurfaceLight
import com.flametv.ui.theme.TextSecondary

/**
 * TMDB Discover + download-request queue.
 *
 * Phone/tablet only for actions: a TV running the same APK can browse but
 * never writes a request, so it can never start a download. The phone app
 * appends to a JSONL queue in the virtual folder; the Termux helper
 * (server-tools/download_requests.py) resolves it from user-configured RSS
 * feeds or a pasted magnet and asks Transmission to download directly into
 * the virtual folder - no second copy, nothing cached on the TV.
 */
@Composable
fun DiscoverScreen(
    viewModel: LibraryViewModel,
    onOpenStream: () -> Unit = {},
    /** Play a title that is already in the library (movie). */
    onPlayLibrary: (MediaItemEntity) -> Unit = {},
    /** Open the library detail page (a TV show's episodes). */
    onOpenLibraryDetails: (MediaItemEntity) -> Unit = {},
    /** Optional TMDB title to open immediately (id to mediaType). */
    initialSelection: Pair<Int, String>? = null
) {
    val context = LocalContext.current
    val canRequest = remember(context) { DeviceRole.canManageDownloads(context) }
    

    val rows by viewModel.discoverRows.collectAsState()
    val searchHits by viewModel.discoverSearchResults.collectAsState()
    val status by viewModel.discoverStatus.collectAsState()
    val loading by viewModel.discoverLoading.collectAsState()
    val requested by viewModel.requestedKeys.collectAsState()
    val requestStates by viewModel.requestStates.collectAsState()
    val message by viewModel.requestMessage.collectAsState()
    val library by viewModel.allItems.collectAsState()
    val torboxItems by viewModel.torboxItems.collectAsState()
    val moreAvailable by viewModel.discoverMoreAvailable.collectAsState()
    val stream by viewModel.streamStatus.collectAsState()
    val streamMessage by viewModel.streamMessage.collectAsState()
    val streamCandidates by viewModel.streamCandidates.collectAsState()
    val streamCandidatesLoading by viewModel.streamCandidatesLoading.collectAsState()
    val tvSeasons by viewModel.discoverTvSeasons.collectAsState()
    val tvEpisodes by viewModel.discoverTvEpisodes.collectAsState()
    val tvEpisodesLoading by viewModel.discoverTvEpisodesLoading.collectAsState()
    val addonSources by viewModel.addonSources.collectAsState()

    var query by remember { mutableStateOf("") }
    // Poster tap opens this title's TMDB detail page (Play / Download /
    // Stream) instead of acting immediately.
    var selected by remember { mutableStateOf<Pair<TmdbItem, String>?>(null) }


    // Load TMDB rows + streaming source list on entry.
    LaunchedEffect(Unit) {
        viewModel.loadCatalogIfNeeded()
    }

    // Open a title picked from the Home page catalogue (once per navigation).
    var handledSelection by remember { mutableStateOf<Pair<Int, String>?>(null) }
    LaunchedEffect(initialSelection, rows) {
        val sel = initialSelection ?: return@LaunchedEffect
        if (handledSelection == sel) return@LaunchedEffect
        val (id, type) = sel
        val found = rows.firstOrNull { it.mediaType == type }
            ?.items?.firstOrNull { it.id == id }
        if (found != null) {
            selected = found to type
            handledSelection = sel
        }
    }

    // As soon as the host reports the stream ready, open the player. The
    // player talks to the same host, so this works identically on phone/TV.
    val streamPlayback by viewModel.streamPlayback.collectAsState()
    LaunchedEffect(streamPlayback?.url) {
        if (!streamPlayback?.url.isNullOrBlank()) {
            onOpenStream()
        }
    }
    LaunchedEffect(stream?.ready, stream?.id, stream?.path) {
        val ready = stream
        if (ready?.ready == true && !ready.path.isNullOrBlank()) {
            onOpenStream()
        }
    }

    val libraryIds = remember(library) {
        library.mapNotNull { it.tmdbId }.toSet()
    }
    val libraryTitles = remember(library) {
        library.map { normalizedTitle(it.title) }.toSet()
    }

    val pagePad = pagePadding()
    val cardWidth = if (isCompactWidth()) 132.dp else 148.dp

    // TMDB detail page for the poster that was picked. Play is enabled only
    // when the title is in the library; Download queues a permanent copy
    // (phone only); Stream plays instantly through the host's TorrServer.
    selected?.let { (item, mediaType) ->
        val key = DownloadRequest.keyFor(mediaType, item.id)
        val inLibrary = when (mediaType) {
            "tv" -> item.id in libraryIds
            else -> item.id in libraryIds ||
                normalizedTitle(item.displayTitle) in libraryTitles
        }
        val libraryEntity = remember(library, item.id, item.displayTitle) {
            library.firstOrNull { it.tmdbId == item.id }
                ?: library.firstOrNull {
                    normalizedTitle(it.title) == normalizedTitle(item.displayTitle)
                }
        }
        if (mediaType == "tv") {
            LaunchedEffect(item.id, item.displayTitle) {
                viewModel.loadDiscoverAllEpisodes(item)
            }
        }
        TmdbDetailView(
            item = item,
            mediaType = mediaType,
            inLibrary = inLibrary,
            canRequest = canRequest,
            requestState = if (key in requested) {
                requestStates[key] ?: "queued"
            } else null,
            stream = stream,
            streamMessage = streamMessage,
            candidates = streamCandidates,
            candidatesLoading = streamCandidatesLoading,
            seasons = if (mediaType == "tv") tvSeasons else emptyList(),
            episodes = if (mediaType == "tv") tvEpisodes else emptyList(),
            episodesLoading = if (mediaType == "tv") tvEpisodesLoading else false,
            onSeasonSelected = { s ->
                if (mediaType == "tv") viewModel.loadDiscoverTvEpisodes(item, s)
            },
            onStreamEpisode = { ep ->
                viewModel.resolveAndStreamInternet(item, mediaType, ep.seasonNumber, ep.episodeNumber)
            },
            onBack = {
                viewModel.dismissStreamCandidates()
                selected = null
            },
            onPlay = {
                val entity = libraryEntity
                if (entity != null) {
                    if (mediaType == "tv") onOpenLibraryDetails(entity)
                    else onPlayLibrary(entity)
                }
            },
            onDownload = { viewModel.requestTitle(item, mediaType) },
            onStream = {
                if (inLibrary) {
                    viewModel.searchStreamCandidates(item, mediaType)
                } else {
                    viewModel.resolveAndStreamInternet(item, mediaType)
                }
            },
            onCast = {
                val entity = libraryEntity
                if (entity != null) {
                    val castUrl = entity.url
                    val title = entity.title
                    DirectLink.sendCast(
                        context.applicationContext,
                        """{"cmd":"cast","url":"$castUrl","title":"$title","pos":0}"""
                    )
                }
            },
            onPickCandidate = { viewModel.pickStreamCandidate(item, mediaType, it) },
            onDismissCandidates = { viewModel.dismissStreamCandidates() },
            onCancelStream = { viewModel.cancelStream() }
        )
        return
    }

    LazyColumn(
        Modifier.fillMaxSize().background(BackgroundBlack),
        contentPadding = PaddingValues(bottom = 44.dp)
    ) {
        item {
            Column(Modifier.padding(start = pagePad, end = pagePad, top = 32.dp)) {
                Text(
                    "Discover", color = Color.White, fontSize = 30.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    if (canRequest) {
                        "Browse the full TMDB catalogue. Tap a poster to open its " +
                            "detail page: ▶ Play when it is in your library, ⬇ Download " +
                            "to save a permanent copy, or ∞ Stream to watch instantly " +
                            "through the phone (nothing is saved, the temporary copy " +
                            "deletes itself afterwards)."
                    } else {
                        "Browse the full TMDB catalogue. Tap a poster to open its " +
                            "detail page: ▶ Play when it is in your library, or ∞ Stream " +
                            "to watch instantly through the phone. Nothing is stored " +
                            "on this device; permanent downloads are queued from the phone."
                    },
                    color = TextSecondary, fontSize = 14.sp, lineHeight = 20.sp,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }


        // Stremio / streaming sources reported by the host -------------------
        if (addonSources.isNotEmpty()) {
            item { SectionTitle("Stream Sources (${addonSources.count { it.enabled }})") }
            item {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = pagePad),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(addonSources, key = { "addon-${it.id}" }) { source ->
                        Box(
                            Modifier.height(52.dp)
                                .background(
                                    if (source.enabled) SurfaceDark else Color(0xFF1A1A1E),
                                    RoundedCornerShape(8.dp)
                                )
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                "${if (source.enabled) "●" else "○"} ${source.name}" +
                                    if (source.health != "healthy") " · ${source.health}" else "",
                                color = if (source.enabled) Color.White else TextSecondary,
                                fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }

        // TMDB search --------------------------------------------------------
        item {
            Column(
                Modifier.padding(start = pagePad, end = pagePad, top = 20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = { Text("Search TMDB…", color = TextSecondary) },
                        singleLine = true,
                        colors = discoverFieldColors(),
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = { viewModel.searchTmdb(query) },
                        enabled = !loading,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF2A2A32), contentColor = Color.White
                        ),
                        modifier = Modifier.height(52.dp)
                            .tvActivate { if (!loading) viewModel.searchTmdb(query) }
                    ) { Text("Search", fontSize = 14.sp, fontWeight = FontWeight.Bold) }
                                    }
                if (loading) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                if (status.isNotBlank()) {
                    Text(status, color = TextSecondary, fontSize = 13.sp, lineHeight = 19.sp)
                }
            }
        }

        // Stream buffering state (shared with the detail page below).
        item {
            StreamBufferingPanel(
                stream = stream,
                streamMessage = streamMessage,
                onCancelStream = { viewModel.cancelStream() },
                modifier = Modifier.padding(start = pagePad, end = pagePad, top = 14.dp)
            )
        }
        if (searchHits.isNotEmpty()) {
            item { SectionTitle("TMDB Search Results") }
            item {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = pagePad),
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    items(searchHits, key = { "search-${it.id}" }) { item ->
                        val mediaType = item.mediaType.ifBlank {
                            if (item.name != null && item.title == null) "tv" else "movie"
                        }
                        val key = DownloadRequest.keyFor(mediaType, item.id)
                        // A TV title that is already on disk must not show
                        // IN LIBRARY just because the first episode matches
                        // its show title; only the tmdbId ever gates movies.
                        val inLibrary = when (mediaType) {
                            "tv" -> item.id in libraryIds
                            else -> item.id in libraryIds ||
                                normalizedTitle(item.displayTitle) in libraryTitles
                        }
                        val tbAvailable = isTorboxAvailable(item.displayTitle, torboxItems)
                        TmdbRequestCard(
                            item = item,
                            width = cardWidth,
                            inLibrary = inLibrary,
                            torboxAvailable = tbAvailable,
                            requestState = if (key in requested) {
                                requestStates[key] ?: "queued"
                            } else null,
                            onOpen = { selected = item to mediaType }
                        )
                    }
                }
            }
        }

        rows.forEach { row ->
            item { SectionTitle(row.title) }
            item {
                val uniqueItems = remember(row.title, row.items) {
                    row.items.distinctBy { it.id }
                }
                LazyRow(
                    contentPadding = PaddingValues(horizontal = pagePad),
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    items(uniqueItems, key = { "${row.mediaType}-${it.id}" }) { item ->
                        val key = DownloadRequest.keyFor(row.mediaType, item.id)
                        val tbAvailable2 = isTorboxAvailable(item.displayTitle, torboxItems)
                        TmdbRequestCard(
                            item = item,
                            width = cardWidth,
                            inLibrary = item.id in libraryIds ||
                                normalizedTitle(item.displayTitle) in libraryTitles,
                            torboxAvailable = tbAvailable2,
                            requestState = if (key in requested) {
                                requestStates[key] ?: "queued"
                            } else null,
                            onOpen = { selected = item to row.mediaType }
                        )
                    }
                }
            }
        }

        // Load the next page of the full TMDB catalogue so every title is
        // browsable (and streamable) on both phone and TV.
        if (moreAvailable) {
            item {
                Box(
                    Modifier.fillMaxWidth().padding(horizontal = pagePad, vertical = 12.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Button(
                        onClick = { viewModel.loadMoreDiscover() },
                        enabled = !loading,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF2A2A32), contentColor = Color.White
                        ),
                        modifier = Modifier.tvActivate {
                            if (!loading) viewModel.loadMoreDiscover()
                        }
                    ) { Text("Load 100 more titles", fontSize = 14.sp, fontWeight = FontWeight.Bold) }
                }
            }
        }

        if (rows.isEmpty() && searchHits.isEmpty() && !loading) {
            item {
                Box(
                    Modifier.fillMaxWidth().height(220.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        "Nothing loaded yet. Wait for server discovery, " +
                            "then reopen Discover.",
                        color = TextSecondary, fontSize = 15.sp
                    )
                }
            }
        }
    }
}

@Composable
fun TmdbRequestCard(
    item: TmdbItem,
    width: androidx.compose.ui.unit.Dp,
    inLibrary: Boolean,
    torboxAvailable: Boolean = false,
    requestState: String?,
    onOpen: () -> Unit
) {
    // Poster tap opens the TMDB detail page (Play / Download / Stream).
    Column(Modifier.width(width)) {
        TvFocusCard(
            modifier = Modifier.height(width * 1.5f).fillMaxWidth(),
            onClick = onOpen
        ) { focused ->
            Box(Modifier.fillMaxSize()) {
                val image = item.posterUrl()
                if (image.isNotBlank()) {
                    AsyncImage(
                        model = image,
                        contentDescription = item.displayTitle,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                    // Clear "this is selected" indicator for TV remote navigation.
                    if (focused) {
                        Box(
                            Modifier.align(Alignment.Center).width(56.dp).height(56.dp)
                                .background(FlameRed),
                            contentAlignment = Alignment.Center
                        ) { Text("▶", color = Color.White, fontSize = 22.sp) }
                    }
                } else {
                    Box(
                        Modifier.fillMaxSize().background(
                            Brush.linearGradient(listOf(SurfaceLight, SurfaceDark))
                        )
                    )
                    Text(
                        item.displayTitle.take(2).uppercase(),
                        color = FlameRed, fontSize = 34.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }
                val badge = when {
                    torboxAvailable -> "TORBOX CLOUD"
                    inLibrary -> "IN LIBRARY"
                    requestState != null -> requestStateLabel(requestState).uppercase()
                    else -> null
                }
                val badgeColor = when {
                    torboxAvailable -> Color(0xFF4CAF50)
                    inLibrary -> Color(0xFF2E7D32)
                    requestState != null -> FlameRed
                    else -> Color.White
                }
                if (badge != null) {
                    Text(
                        badge,
                        color = Color.White, fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.TopStart)
                            .padding(6.dp)
                            .background(
                                badgeColor,
                                RoundedCornerShape(4.dp)
                            )
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        }
        Text(
            item.displayTitle, color = Color.White, fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold, maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp, start = 2.dp)
        )
        Text(
            buildString {
                val year = (item.releaseDate ?: item.firstAirDate)?.take(4)
                if (!year.isNullOrBlank()) append(year)
                if (item.voteAverage > 0f) {
                    if (isNotEmpty()) append("  ")
                    append("★ %.1f".format(item.voteAverage))
                }
            },
            color = TextSecondary, fontSize = 11.sp,
            modifier = Modifier.padding(start = 2.dp)
        )
        val hint = when {
            inLibrary -> "Already in library"
            requestState != null -> requestStateLabel(requestState)
            else -> "Tap for details"
        }
        Text(
            hint,
            color = if (inLibrary) Color(0xFF8BC34A) else TextSecondary,
            fontSize = 11.sp, maxLines = 1,
            modifier = Modifier.padding(start = 2.dp, top = 2.dp)
        )
    }
}

/**
 * TMDB detail page opened by tapping a poster. Three actions:
 *  - ▶ Play: only when the title is already in the library (a TV show opens
 *    its library episode list). Disabled otherwise.
 *  - ⬇ Download: queue a permanent download (phone only; disabled on TV,
 *    when already in the library, or already queued).
 *  - ∞ Stream: watch instantly through the phone host's TorrServer; the
 *    temporary copy deletes itself when playback ends.
 */
@Composable
private fun TmdbDetailView(
    item: TmdbItem,
    mediaType: String,
    inLibrary: Boolean,
    canRequest: Boolean,
    requestState: String?,
    stream: StreamStatus?,
    streamMessage: String,
    candidates: List<com.flametv.data.network.StreamCandidate>?,
    candidatesLoading: Boolean,
    seasons: List<TmdbSeason> = emptyList(),
    episodes: List<TmdbEpisode> = emptyList(),
    episodesLoading: Boolean = false,
    onSeasonSelected: (Int) -> Unit = {},
    onStreamEpisode: (TmdbEpisode) -> Unit = {},
    onBack: () -> Unit,
    onPlay: () -> Unit,
    onDownload: () -> Unit,
    onStream: () -> Unit,
    onCast: () -> Unit,
    onPickCandidate: (com.flametv.data.network.StreamCandidate) -> Unit,
    onDismissCandidates: () -> Unit,
    onCancelStream: () -> Unit
) {
    val pagePad = pagePadding()
    val overviewEndPad = if (isCompactWidth()) pagePad else 200.dp
    val textFraction = if (isCompactWidth()) 0.95f else 0.65f
    val backdrop = item.backdropUrl().ifBlank { item.posterUrl() }

    LazyColumn(
        Modifier.fillMaxSize().background(BackgroundBlack),
        contentPadding = PaddingValues(bottom = 48.dp)
    ) {
        item {
            Box(Modifier.fillMaxWidth().height(400.dp)) {
                if (backdrop.isNotBlank()) {
                    AsyncImage(
                        backdrop, null, Modifier.fillMaxSize(),
                        contentScale = ContentScale.Crop
                    )
                } else {
                    Box(
                        Modifier.fillMaxSize().background(
                            Brush.linearGradient(listOf(SurfaceLight, SurfaceDark))
                        )
                    )
                }
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.horizontalGradient(
                            listOf(
                                Color.Black.copy(alpha = 0.85f),
                                Color.Black.copy(alpha = 0.3f),
                                Color.Transparent
                            )
                        )
                    )
                )
                Column(
                    Modifier.align(Alignment.BottomStart)
                        .padding(start = pagePad, bottom = 30.dp)
                        .fillMaxWidth(textFraction)
                ) {
                    Text(
                        item.displayTitle, color = Color.White, fontSize = 40.sp,
                        fontWeight = FontWeight.Bold, maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    val meta = buildString {
                        val year = (item.releaseDate ?: item.firstAirDate)?.take(4)
                        if (!year.isNullOrBlank()) append("$year  ")
                        if (item.voteAverage > 0f) append("★ %.1f  ".format(item.voteAverage))
                        append(if (mediaType == "tv") "TV Series" else "Movie")
                    }
                    Text(meta, color = TextSecondary, fontSize = 15.sp, modifier = Modifier.padding(top = 8.dp))
                    // FlowRow, not Row: Back/Play/Download/Stream/Cast
                    // overflow a phone-width screen and pushed the
                    // Stream button off-screen entirely.
                    FlowRow(
                        Modifier.padding(top = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = onBack, shape = RoundedCornerShape(6),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF6D6D6E).copy(alpha = 0.7f),
                                contentColor = Color.White
                            ),
                            modifier = Modifier.height(48.dp).tvActivate { onBack() }
                        ) { Text("←  Back", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
                        Button(
                            onClick = onPlay, enabled = inLibrary,
                            shape = RoundedCornerShape(6),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color.White, contentColor = Color.Black,
                                disabledContainerColor = Color(0xFF3A3A44),
                                disabledContentColor = Color(0xFF9E9EA7)
                            ),
                            modifier = Modifier.height(48.dp).tvActivate { if (inLibrary) onPlay() }
                        ) {
                            Text(
                                if (inLibrary) "▶  Play" else "▶  Play · not in library",
                                fontSize = 16.sp, fontWeight = FontWeight.Bold
                            )
                        }
                        Button(
                            onClick = onDownload,
                            enabled = canRequest && !inLibrary && requestState == null,
                            shape = RoundedCornerShape(6),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF2A2A32), contentColor = Color.White,
                                disabledContainerColor = Color(0xFF3A3A44),
                                disabledContentColor = Color(0xFF9E9EA7)
                            ),
                            modifier = Modifier.height(48.dp)
                                .tvActivate {
                                    if (canRequest && !inLibrary && requestState == null) onDownload()
                                }
                        ) {
                            Text(
                                when {
                                    inLibrary -> "⬇  Download · in library"
                                    !canRequest -> "⬇  Download · phone only"
                                    requestState != null -> "⬇  ${requestStateLabel(requestState)}"
                                    else -> "⬇  Download"
                                },
                                fontSize = 16.sp, fontWeight = FontWeight.Bold
                            )
                        }
                        Button(
                            onClick = onStream, shape = RoundedCornerShape(6),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = FlameRed, contentColor = Color.White
                            ),
                            modifier = Modifier.height(48.dp).tvActivate { onStream() }
                        ) {
                            Text("∞  Stream", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        }
                        Spacer(Modifier.width(8.dp))
                        Button(
                            onClick = onCast, shape = RoundedCornerShape(6),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF2A2A32), contentColor = Color.White
                            ),
                            modifier = Modifier.height(48.dp).tvActivate { onCast() }
                        ) {
                            Text("📺 Cast", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
        if (mediaType == "tv") {
            item {
                Column(
                    Modifier.padding(start = pagePad, end = overviewEndPad, top = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("All Episodes", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                    if (episodesLoading) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else {
                        // Group ALL episodes by season so every episode of the
                        // series is listed (not just one season's worth).
                        val bySeason = episodes.groupBy { it.seasonNumber }
                            .toSortedMap()
                        bySeason.forEach { (seasonNum, eps) ->
                            SeasonEpisodeRow(seasonNum, eps, onStreamEpisode)
                        }
                        if (episodes.isEmpty()) {
                            Text(
                                "No episodes found. Check TMDB API key in Server Setup, " +
                                    "or use Stream to play.",
                                color = TextSecondary, fontSize = 14.sp, lineHeight = 20.sp
                            )
                        }
                    }
                }
            }
        }
        item {
            StreamBufferingPanel(
                stream = stream,
                streamMessage = streamMessage,
                onCancelStream = onCancelStream,
                modifier = Modifier.padding(start = pagePad, end = overviewEndPad, top = 14.dp)
            )
        }
        item {
            CandidatePickerPanel(
                candidates = candidates,
                loading = candidatesLoading,
                onPick = onPickCandidate,
                onDismiss = onDismissCandidates,
                modifier = Modifier.padding(start = pagePad, end = overviewEndPad, top = 14.dp)
            )
        }
        item {
            Text(
                item.overview.ifBlank { "No synopsis available for this title." },
                color = Color(0xFFE5E5E5), fontSize = 16.sp, lineHeight = 24.sp,
                modifier = Modifier.padding(start = pagePad, end = overviewEndPad, top = 24.dp)
            )
        }
    }
}

/** Ranked source picker shown when Stream finds multiple host candidates. */
@Composable
private fun CandidatePickerPanel(
    candidates: List<com.flametv.data.network.StreamCandidate>?,
    loading: Boolean,
    onPick: (com.flametv.data.network.StreamCandidate) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (!loading && candidates == null) return
    Column(
        modifier.fillMaxWidth()
            .background(Color(0xFF1C1C22), RoundedCornerShape(10.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            if (loading) "Searching sources…" else "Choose a stream source",
            color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold
        )
        if (loading) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(
                "Checking configured torrent hosts for the best match.",
                color = TextSecondary, fontSize = 12.sp
            )
        } else {
            val list = candidates.orEmpty()
            Text(
                "Top ${list.size} match${if (list.size == 1) "" else "es"} (best first). Pick one to stream.",
                color = TextSecondary, fontSize = 12.sp
            )
            list.forEach { c ->
                val sizeLabel = if (c.size > 0) {
                    " · %.2f GiB".format(c.size / 1073741824.0)
                } else ""
                val disabled = c.overBudget
                Column(
                    Modifier.fillMaxWidth()
                        .background(Color(0xFF2A2A32), RoundedCornerShape(8.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        c.title.ifBlank { "(unnamed source)" },
                        color = if (disabled) Color(0xFF9E9EA7) else Color.White,
                        fontSize = 13.sp, fontWeight = FontWeight.Medium,
                        maxLines = 2, overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        (c.metaLine.ifBlank { "source" }) + sizeLabel +
                            if (disabled) " · too large for free space" else "",
                        color = if (disabled) Color(0xFFFFAB91) else Color(0xFFFFCC80),
                        fontSize = 11.sp
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { if (!disabled) onPick(c) },
                            enabled = !disabled,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = FlameRed, contentColor = Color.White,
                                disabledContainerColor = Color(0xFF3A3A44),
                                disabledContentColor = Color(0xFF9E9EA7)
                            ),
                            modifier = Modifier.height(36.dp).tvActivate { if (!disabled) onPick(c) }
                        ) {
                            Text(if (disabled) "Too large" else "Stream this", fontSize = 12.sp)
                        }
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = onDismiss,
                colors = ButtonDefaults.buttonColors(
                    containerColor = Color(0xFF3A3A44), contentColor = Color.White
                ),
                modifier = Modifier.tvActivate { onDismiss() }
            ) { Text("Close", fontSize = 12.sp) }
        }
    }
}

/** Buffering/cancel panel shown while a TorrServer stream prepares. */
@Composable
private fun StreamBufferingPanel(
    stream: StreamStatus?,
    streamMessage: String,
    onCancelStream: () -> Unit,
    modifier: Modifier = Modifier
) {
    val active = stream
    val showPanel = active != null && !active.ready &&
        active.state != "stopped" && !active.failed
    if (!showPanel && streamMessage.isBlank()) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (showPanel && active != null) {
            Column(
                Modifier.fillMaxWidth()
                    .background(Color(0xFF1C1C22), RoundedCornerShape(10.dp))
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "Preparing “${active.title}”…",
                    color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold
                )
                val fraction = active.progress.coerceIn(0f, 1f)
                if (active.progress > 0f) {
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth()
                    )
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                Text(
                    active.detail.ifBlank { "Buffering…" },
                    color = TextSecondary, fontSize = 12.sp, lineHeight = 18.sp
                )
                Text(
                    active.label.ifBlank {
                        if (active.kind == "library") {
                            "Library file · saved on phone"
                        } else {
                            "TorrServer stream · temporary — nothing saved"
                        }
                    },
                    color = Color(0xFFFFCC80), fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold
                )
                if (active.freeBytes > 0 && active.budgetBytes > 0) {
                    Text(
                        "Phone storage: %.1f GiB free \u00b7 a new stream may use up to %.1f GiB".format(
                            active.freeBytes / 1073741824.0,
                            active.budgetBytes / 1073741824.0
                        ),
                        color = TextSecondary, fontSize = 12.sp, lineHeight = 18.sp
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onCancelStream,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF3A3A44), contentColor = Color.White
                        ),
                        modifier = Modifier.tvActivate { onCancelStream() }
                    ) { Text("Cancel", fontSize = 12.sp) }
                }
            }
        }
        if (streamMessage.isNotBlank()) {
            Text(
                streamMessage,
                color = Color(0xFFFF8A80), fontSize = 13.sp, lineHeight = 19.sp
            )
        }
    }
}

@Composable
private fun discoverFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = Color.White, unfocusedTextColor = Color.White,
    focusedBorderColor = Color.White, unfocusedBorderColor = Color(0xFF555555),
    focusedContainerColor = Color(0xFF1C1C22),
    unfocusedContainerColor = Color(0xFF1C1C22),
    cursorColor = Color.White
)

/** Check if a TMDB title is available in TorBox cloud. */
private fun isTorboxAvailable(title: String, torboxItems: List<TorBoxClient.TorBoxItem>): Boolean {
    if (title.isBlank() || torboxItems.isEmpty()) return false
    val t = title.lowercase()
    return torboxItems.any { item ->
        item.name.lowercase().contains(t) || t.contains(item.name.lowercase().take(20))
    }
}

private fun requestStateLabel(state: String): String = when (state) {
    "queued" -> "Queued ✓"
    "matched" -> "Matched ✓"
    "downloading" -> "Downloading…"
    "downloaded" -> "Ready ✓"
    "duplicate" -> "Already queued ✓"
    "no-source" -> "Waiting for source"
    "blocked" -> "Phone only"
    "error" -> "Retry from phone"
    else -> state.replaceFirstChar { it.uppercase() }
}

/** Renders one season header plus all its episodes as streamable rows. */
@Composable
private fun SeasonEpisodeRow(
    seasonNum: Int,
    eps: List<TmdbEpisode>,
    onStreamEpisode: (TmdbEpisode) -> Unit
) {
    Text(
        "Season $seasonNum",
        color = Color(0xFFB3B3B3), fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        modifier = Modifier.padding(top = 10.dp)
    )
    eps.sortedWith(compareBy({ it.episodeNumber })).forEach { ep ->
        Row(
            Modifier.fillMaxWidth()
                .background(Color(0xFF1C1C22), RoundedCornerShape(8.dp))
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(Modifier.weight(1f)) {
                Text("S%02dE%02d".format(ep.seasonNumber, ep.episodeNumber) +
                        (if (ep.name.isNotBlank()) " · ${ep.name}" else ""),
                    color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                if (ep.overview.isNotBlank()) {
                    Text(ep.overview, color = TextSecondary, fontSize = 11.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp))
                }
            }
            Button(
                onClick = { onStreamEpisode(ep) },
                colors = ButtonDefaults.buttonColors(containerColor = FlameRed, contentColor = Color.White),
                modifier = Modifier.height(36.dp).tvActivate { onStreamEpisode(ep) }
            ) { Text("∞  Stream", fontSize = 12.sp) }
        }
    }
}
