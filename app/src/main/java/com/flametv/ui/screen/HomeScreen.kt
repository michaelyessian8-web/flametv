package com.flametv.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.flametv.automation.DownloadRequest
import com.flametv.data.database.MediaItemEntity
import com.flametv.data.network.TorBoxClient
import com.flametv.data.network.TmdbItem
import com.flametv.ui.DiscoverRow
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.component.MediaCard
import com.flametv.ui.component.SectionTitle
import com.flametv.ui.groupedShows
import com.flametv.ui.isCompactWidth
import com.flametv.ui.normalizedTitle
import com.flametv.ui.pagePadding
import com.flametv.ui.tvActivate
import com.flametv.ui.theme.BackgroundBlack
import com.flametv.ui.theme.SurfaceDark
import com.flametv.ui.theme.TextSecondary

@Composable
fun HomeScreen(
    viewModel: LibraryViewModel,
    onOpenDetails: (MediaItemEntity) -> Unit,
    onPlay: (MediaItemEntity) -> Unit,
    /** Open a TMDB catalogue title in the Discover detail view (Play/Download/Stream). */
    onOpenCatalog: (TmdbItem, String) -> Unit = { _, _ -> },
    onOpenDiscover: () -> Unit = {}
) {
    val continueWatching by viewModel.continueWatching.collectAsState()
    val recentlyAdded by viewModel.recentlyAdded.collectAsState()
    val movies by viewModel.movies.collectAsState()
    val episodes by viewModel.episodes.collectAsState()
    val discoverRows by viewModel.discoverRows.collectAsState()
    val discoverLoading by viewModel.discoverLoading.collectAsState()
    val addonSources by viewModel.addonSources.collectAsState()
    val requested by viewModel.requestedKeys.collectAsState()
    val requestStates by viewModel.requestStates.collectAsState()
    val library by viewModel.allItems.collectAsState()
    val torboxItems by viewModel.torboxItems.collectAsState()
    val discoverStatus by viewModel.discoverStatus.collectAsState()

    LaunchedEffect(Unit) {
        viewModel.loadCatalogIfNeeded()
    }

    val hero = continueWatching.firstOrNull() ?: recentlyAdded.firstOrNull()
    val pagePad = pagePadding()
    val cardWidth = if (isCompactWidth()) 132.dp else 148.dp

    val libraryIds = remember(library) { library.mapNotNull { it.tmdbId }.toSet() }
    val libraryTitles = remember(library) { library.map { normalizedTitle(it.title) }.toSet() }

    // Group the flat Discover rows into home sections.
    val popular = remember(discoverRows) {
        discoverRows.filter { it.title.startsWith("Most Popular") }.mergeCatalogItems()
    }
    val trending = remember(discoverRows) {
        discoverRows.filter { it.title.startsWith("Trending") }.mergeCatalogItems()
    }
    val providerSections = remember(discoverRows) {
        val names = discoverRows.mapNotNull { row ->
            row.title.removeSuffix(" Movies").removeSuffix(" TV Shows")
                .takeIf { it != row.title }
        }.distinct()
        names.mapNotNull { name ->
            val rows = discoverRows.filter {
                it.title == "$name Movies" || it.title == "$name TV Shows"
            }
            val merged = rows.mergeCatalogItems()
            merged.takeIf { it.isNotEmpty() }?.let { name to it }
        }
    }
    val sourceSections = remember(discoverRows) {
        discoverRows.filter {
            !it.title.startsWith("Most Popular") &&
                !it.title.startsWith("Trending") &&
                !it.title.endsWith(" Movies") &&
                !it.title.endsWith(" TV Shows")
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().background(BackgroundBlack),
        contentPadding = PaddingValues(bottom = 40.dp)
    ) {
        if (hero != null) {
            item { HeroBanner(item = hero, onPlay = { onPlay(hero) }, onDetails = { onOpenDetails(hero) }) }
        } else {
            item {
                Box(Modifier.fillMaxWidth().height(300.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Welcome to FlameTV", color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.Bold)
                        Text(
                            "Wait for server discovery, then reopen Discover.",
                            color = Color(0xFFB3B3B3), fontSize = 16.sp,
                            modifier = Modifier.padding(top = 12.dp)
                        )
                    }
                }
            }
        }

        if (discoverLoading && discoverRows.isEmpty()) {
            item {
                LinearProgressIndicator(
                    Modifier.fillMaxWidth().padding(start = pagePad, end = pagePad, top = 12.dp)
                )
            }
        }

        if (discoverStatus.isNotBlank() && (discoverRows.isEmpty() || discoverStatus.contains("TMDB API key", ignoreCase = true))) {
            item {
                Column(Modifier.fillMaxWidth().padding(horizontal = pagePad, vertical = 10.dp)) {
                    Text(discoverStatus, color = TextSecondary, fontSize = 14.sp)
                    if (discoverStatus.contains("TMDB API key", ignoreCase = true)) {
                        Text(
                            "Server Setup -> paste TMDB API key (free: themoviedb.org/settings/api) -> Save. Then come back to Home.",
                            color = Color.White, fontSize = 13.sp,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                }
            }
        }

        if (continueWatching.isNotEmpty()) {
            item { SectionTitle("Continue Watching") }
            item {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = pagePad),
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    items(continueWatching, key = { "cw-${it.id}" }) { item ->
                        // Poster tap opens the detail page (like every other
                        // row); the hero Play button stays the direct-play path.
                        val tbAvailable = isTorboxAvailable(item.title, torboxItems)
                        MediaCard(item = item, torboxAvailable = tbAvailable, onClick = { onOpenDetails(item) })
                    }
                }
            }
        }

        // Streaming catalogue: Most Popular, Trending, per-provider sections,
        // and keyless sources. Poster tap opens Play / Download / Stream.
        if (popular.isNotEmpty()) {
            item { SectionTitle("Most Popular") }
            catalogRail(
                entries = popular,
                cardWidth = cardWidth,
                pagePad = pagePad,
                libraryIds = libraryIds,
                libraryTitles = libraryTitles,
                requested = requested,
                requestStates = requestStates,
                onOpenCatalog = onOpenCatalog,
                keyPrefix = "popular"
            )
        }
        if (trending.isNotEmpty()) {
            item { SectionTitle("Trending") }
            catalogRail(
                entries = trending,
                cardWidth = cardWidth,
                pagePad = pagePad,
                libraryIds = libraryIds,
                libraryTitles = libraryTitles,
                requested = requested,
                requestStates = requestStates,
                onOpenCatalog = onOpenCatalog,
                keyPrefix = "trending"
            )
        }

        providerSections.forEach { (name, entries) ->
            item { SectionTitle(name) }
            catalogRail(
                entries = entries,
                cardWidth = cardWidth,
                pagePad = pagePad,
                libraryIds = libraryIds,
                libraryTitles = libraryTitles,
                requested = requested,
                requestStates = requestStates,
                onOpenCatalog = onOpenCatalog,
                keyPrefix = "provider-$name"
            )
        }

        if (sourceSections.isNotEmpty() || addonSources.isNotEmpty()) {
            item { SectionTitle("Sources") }
            if (addonSources.isNotEmpty()) {
                item {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = pagePad),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        items(addonSources, key = { "src-${it.id}" }) { source ->
                            Box(
                                Modifier.height(50.dp)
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
            sourceSections.forEach { row ->
                item { SectionTitle(row.title) }
                catalogRail(
                    entries = row.items.map { it to row.mediaType },
                    cardWidth = cardWidth,
                    pagePad = pagePad,
                    libraryIds = libraryIds,
                    libraryTitles = libraryTitles,
                    requested = requested,
                    requestStates = requestStates,
                    onOpenCatalog = onOpenCatalog,
                    keyPrefix = "source-${row.title}"
                )
            }
            item {
                Box(
                    Modifier.fillMaxWidth().padding(horizontal = pagePad, vertical = 8.dp)
                ) {
                    Button(
                        onClick = onOpenDiscover,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF2A2A32), contentColor = Color.White
                        ),
                        modifier = Modifier.tvActivate(onOpenDiscover)
                    ) { Text("Open Discover", fontSize = 14.sp, fontWeight = FontWeight.Bold) }
                }
            }
        }

        if (recentlyAdded.isNotEmpty()) {
            item { SectionTitle("Recently Added") }
            item {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = pagePad),
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    items(recentlyAdded.take(20), key = { "ra-${it.id}" }) { item ->
                        val tbAvailable = isTorboxAvailable(item.title, torboxItems)
                        MediaCard(item = item, torboxAvailable = tbAvailable, onClick = { onOpenDetails(item) })
                    }
                }
            }
        }

        if (movies.isNotEmpty()) {
            item { SectionTitle("Movies") }
            item {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = pagePad),
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    items(movies, key = { "mv-${it.id}" }) { item ->
                        val tbAvailable = isTorboxAvailable(item.title, torboxItems)
                        MediaCard(item = item, torboxAvailable = tbAvailable, onClick = { onOpenDetails(item) })
                    }
                }
            }
        }

        val shows = groupedShows(episodes)
        if (shows.isNotEmpty()) {
            item { SectionTitle("TV Shows") }
            item {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = pagePad),
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    items(shows, key = { "tv-${it.showKey}" }) { item ->
                        val tbAvailable = isTorboxAvailable(item.title, torboxItems)
                        MediaCard(
                            item = item,
                            subtitleOverride = if (item.year != null) "${item.year}" else "TV Series",
                            torboxAvailable = tbAvailable,
                            onClick = { onOpenDetails(item) }
                        )
                    }
                }
            }
        }
    }
}

/** Check if a title is available in TorBox cloud. */
private fun isTorboxAvailable(title: String, torboxItems: List<TorBoxClient.TorBoxItem>): Boolean {
    if (title.isBlank() || torboxItems.isEmpty()) return false
    val t = title.lowercase()
    return torboxItems.any { item ->
        item.name.lowercase().contains(t) || t.contains(item.name.lowercase().take(20))
    }
}

/** Merge movie + TV rows of a section into one deduplicated catalogue rail. */
private fun List<DiscoverRow>.mergeCatalogItems(): List<Pair<TmdbItem, String>> {
    return flatMap { row -> row.items.map { it to row.mediaType } }
        .distinctBy { (item, _) -> item.id }
}

/** One LazyListScope item: a horizontal rail for one TMDB catalogue section. */
private fun LazyListScope.catalogRail(
    entries: List<Pair<TmdbItem, String>>,
    cardWidth: androidx.compose.ui.unit.Dp,
    pagePad: androidx.compose.ui.unit.Dp,
    libraryIds: Set<Int>,
    libraryTitles: Set<String>,
    requested: Set<String>,
    requestStates: Map<String, String>,
    onOpenCatalog: (TmdbItem, String) -> Unit,
    keyPrefix: String
) {
    item(key = "$keyPrefix-rail") {
        val uniqueItems = entries.take(30)
        LazyRow(
            contentPadding = PaddingValues(horizontal = pagePad),
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            items(uniqueItems, key = { "$keyPrefix-${it.first.id}" }) { entry ->
                val (item, mediaType) = entry
                val key = DownloadRequest.keyFor(mediaType, item.id)
                val inLibrary = when (mediaType) {
                    "tv" -> item.id in libraryIds
                    else -> item.id in libraryIds ||
                        normalizedTitle(item.displayTitle) in libraryTitles
                }
                TmdbRequestCard(
                    item = item,
                    width = cardWidth,
                    inLibrary = inLibrary,
                    requestState = if (key in requested) {
                        requestStates[key] ?: "queued"
                    } else null,
                    onOpen = { onOpenCatalog(item, mediaType) }
                )
            }
        }
    }
}

@Composable
private fun HeroBanner(item: MediaItemEntity, onPlay: () -> Unit, onDetails: () -> Unit) {
    val heroCompact = isCompactWidth()
    Box(Modifier.fillMaxWidth().height(if (heroCompact) 300.dp else 420.dp)) {
        val backdrop = item.backdropUrl.ifBlank { item.episodeStillUrl }.ifBlank { item.posterUrl }
        if (backdrop.isNotBlank()) {
            AsyncImage(
                model = backdrop, contentDescription = null,
                contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()
            )
        }
        Box(
            Modifier.fillMaxSize().background(
                Brush.horizontalGradient(
                    listOf(Color.Black.copy(alpha = 0.85f), Color.Black.copy(alpha = 0.35f), Color.Transparent)
                )
            )
        )
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    listOf(Color.Transparent, BackgroundBlack.copy(alpha = 0.9f)),
                    startY = 600f
                )
            )
        )
        Column(
            Modifier.align(Alignment.BottomStart)
                .padding(start = pagePadding(), end = pagePadding(), bottom = 36.dp)
                .fillMaxWidth(if (heroCompact) 0.95f else 0.62f)
        ) {
            Text(
                text = item.title.uppercase(),
                color = Color.White, fontSize = 44.sp, fontWeight = FontWeight.Bold, maxLines = 2
            )
            val meta = buildString {
                if (item.isTv) append("S${item.season ?: 0}:E${item.episode ?: 0}  ")
                if (item.year != null) append("${item.year}  ")
                if (item.rating > 0f) append("★ %.1f  ".format(item.rating))
                if (item.progressFraction > 0f) append("Resume • %d%% watched".format((item.progressFraction * 100).toInt()))
            }
            if (meta.isNotBlank()) {
                Text(meta, color = Color(0xFFCCCCCC), fontSize = 15.sp, modifier = Modifier.padding(top = 10.dp))
            }
            Text(
                text = item.overview.ifBlank { item.episodeOverview },
                color = Color(0xFFE5E5E5), fontSize = 15.sp, maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 10.dp)
            )
            Row(
                Modifier.padding(top = 20.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                // Initial focus target for the remote: pressing OK on this hero Play works on entry.
                Button(
                    onClick = onPlay,
                    shape = RoundedCornerShape(6),
                    colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                    modifier = Modifier.height(48.dp).tvActivate(onPlay)
                ) { Text("▶  Play", fontSize = 17.sp, fontWeight = FontWeight.Bold) }
                Button(
                    onClick = onDetails,
                    shape = RoundedCornerShape(6),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF6D6D6E).copy(alpha = 0.7f), contentColor = Color.White
                    ),
                    modifier = Modifier.height(48.dp).tvActivate(onDetails)
                ) { Text("More Info", fontSize = 17.sp, fontWeight = FontWeight.Bold) }
            }
        }
    }
}
