package com.flametv.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.flametv.data.database.MediaItemEntity
import com.flametv.data.network.TorBoxClient
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.component.PosterCard
import com.flametv.ui.component.TvFocusCard
import com.flametv.ui.groupedShows
import com.flametv.ui.distinctMovies
import com.flametv.ui.pagePadding
import com.flametv.ui.theme.BackgroundBlack
import com.flametv.ui.theme.TextSecondary
import com.flametv.ui.tvClickable
import com.flametv.ui.tvFocusBorder

private val episodeMarker = Regex("""S\d{1,2}E\d{1,2}""", RegexOption.IGNORE_CASE)
private val episodeNumber = Regex("""S(\d{1,2})E(\d{1,2})""", RegexOption.IGNORE_CASE)

/** Movies / TV Shows library - adaptive poster grid. */
private fun normalizeShowTitle(raw: String): String =
    raw.replace(Regex("""\s*[\(\[]\s*(?:19|20)\d{2}\s*[\)\]]\s*$"""), "")
        .replace(Regex("""\s+"""), " ")
        .trim()
        .lowercase()

/** Show title for a cloud card, stripped of any SxxExx / episode noise. */
private fun cloudShowLabel(tb: TorBoxClient.TorBoxItem): String {
    val raw = tb.showTitle.ifBlank {
        tb.displayTitle.replace(Regex("""\s*[-–]\s*S\d{1,2}E\d{1,2}.*$""", RegexOption.IGNORE_CASE), "")
    }
    return raw.trim().ifBlank { tb.name }
}

private fun cloudPosterUrl(tb: TorBoxClient.TorBoxItem): String =
    tb.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" } ?: ""

/**
 * Adaptive poster grid shared by Movies / TV Shows / Search.
 * Column count and poster width are derived from the actual window width:
 * about 2 across on a small phone, up to 8 across on a TV - the grid reflows
 * automatically when the phone rotates from portrait to landscape.
 */
@Composable
private fun PosterGrid(
    display: List<MediaItemEntity>,
    torboxItems: List<TorBoxClient.TorBoxItem> = emptyList(),
    cloudShowCardIds: Set<Int> = emptySet(),
    topPadding: androidx.compose.ui.unit.Dp = 0.dp,
    onOpenDetails: (MediaItemEntity) -> Unit,
    onPlayCloud: (TorBoxClient.TorBoxItem) -> Unit = {},
    onOpenCloudShow: (Int) -> Unit = {}
) {
    val torboxNames = torboxItems.map { it.name.lowercase() }.toSet()
    val pagePad = pagePadding()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val cols = (maxWidth.value / 180f).toInt().coerceIn(2, 8)
        val cellWidth = (maxWidth - pagePad * 2 - 20.dp * (cols - 1)) / cols
        val rows = display.chunked(cols)
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = pagePad, end = pagePad, top = topPadding, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(28.dp)
        ) {
            items(rows, key = { row -> "row-${row.firstOrNull()?.id}-${row.size}" }) { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                    row.forEach { item ->
                        val torboxAvailable = torboxNames.any { tbName ->
                            item.title.lowercase() in tbName || tbName.take(25) in item.title.lowercase()
                        }
                        PosterCard(item = item, width = cellWidth, torboxAvailable = torboxAvailable, onClick = {
                            if (item.id < 0) {
                                if (item.id in cloudShowCardIds) {
                                    onOpenCloudShow(item.id)
                                } else {
                                    val tb = torboxItems.firstOrNull {
                                        -(if (it.cardId != 0) it.cardId else it.id) == item.id
                                    }
                                    if (tb != null) onPlayCloud(tb) else onOpenDetails(item)
                                }
                            } else onOpenDetails(item)
                        })
                    }
                }
            }
        }
    }
}

@Composable
fun LibraryScreen(
    title: String,
    items: List<MediaItemEntity>,
    isShows: Boolean,
    torboxItems: List<TorBoxClient.TorBoxItem> = emptyList(),
    onOpenDetails: (MediaItemEntity) -> Unit,
    onPlayCloud: (TorBoxClient.TorBoxItem) -> Unit = {},
    onOpenCloudShow: (String) -> Unit = {}
) {
    // Merge TorBox cloud titles into the library display (no separate tab).
    // TV season packs collapse to ONE poster per show; tapping it opens the
    // episode list so any episode can be played without repeating the poster.
    val episodeGroups = linkedMapOf<String, MutableList<TorBoxClient.TorBoxItem>>()
    val movies = linkedMapOf<String, TorBoxClient.TorBoxItem>()
    torboxItems.forEach { tb ->
        val label = tb.displayTitle.ifBlank { tb.name }
        val showKey = normalizeShowTitle(cloudShowLabel(tb))
        if (episodeMarker.containsMatchIn(label) || episodeMarker.containsMatchIn(tb.name)) {
            episodeGroups.getOrPut(showKey) { mutableListOf() }.add(tb)
        } else if (showKey.isNotBlank() && !movies.containsKey(showKey)) {
            movies[showKey] = tb
        }
    }
    var nextShowCardId = -10_000_000
    val cloudShowCardIds = mutableSetOf<Int>()
    val showCardTitles = mutableMapOf<Int, String>()
    val cloudCards = buildList {
        episodeGroups.forEach { (_, eps) ->
            val first = eps.first()
            val cardId = nextShowCardId--
            val showLabel = cloudShowLabel(first)
            cloudShowCardIds.add(cardId)
            showCardTitles[cardId] = showLabel
            add(MediaItemEntity(
                id = cardId,
                url = "",
                fileName = first.name,
                title = showLabel,
                isTv = true,
                posterUrl = cloudPosterUrl(first),
                tmdbId = null
            ))
        }
        movies.forEach { (_, tb) ->
            add(MediaItemEntity(
                id = -(if (tb.cardId != 0) tb.cardId else tb.id),
                url = "",
                fileName = tb.name,
                title = tb.displayTitle.ifBlank { tb.name },
                isTv = false,
                posterUrl = cloudPosterUrl(tb),
                tmdbId = null
            ))
        }
    }
    val baseDisplay = if (isShows) groupedShows(items.filter { it.isTv }) else distinctMovies(items)
    val cloudFiltered = when {
        title.equals("Movies", ignoreCase = true) -> cloudCards.filter { !it.isTv }
        isShows -> cloudCards.filter { it.isTv }
        else -> cloudCards
    }
    // Dedupe: a title already in the local library (or repeated) appears once.
    val seen = LinkedHashSet<String>()
    val baseDedup = baseDisplay.filter {
        val key = normalizeShowTitle(it.title)
        seen.add(key)
    }
    val cloudDedup = cloudFiltered.filter {
        val key = normalizeShowTitle(it.title)
        if (key.isBlank()) false else seen.add(key)
    }
    // Local library files (synced from the host, real URL) play instantly
    // without buffering - surface them before cloud/TorBox titles so
    // downloaded episodes (e.g. Harry Potter S01E01/E02) are at the top
    // and tap-to-play immediately.
    val display = (baseDedup + cloudDedup).sortedWith(
        compareBy<MediaItemEntity> { it.url.isBlank() }
            .thenBy { it.title.lowercase() }
    )
    val pagePad = pagePadding()
    Column(Modifier.fillMaxSize().background(BackgroundBlack)) {
        Text(
            title, color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = pagePad, top = 32.dp, bottom = 16.dp)
        )
        if (display.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    "Nothing here yet.\nSync your virtual folder from Server Setup.",
                    color = TextSecondary, fontSize = 17.sp, textAlign = TextAlign.Center
                )
            }
        } else {
            PosterGrid(
                display = display,
                torboxItems = torboxItems,
                cloudShowCardIds = cloudShowCardIds,
                onOpenDetails = onOpenDetails,
                onPlayCloud = onPlayCloud,
                onOpenCloudShow = { id -> showCardTitles[id]?.let(onOpenCloudShow) }
            )
        }
    }
}

/** Episode picker for a single cloud TV show (one poster in Library/TV Shows). */
@Composable
fun CloudShowScreen(
    showTitle: String,
    episodes: List<TorBoxClient.TorBoxItem>,
    posterUrl: String,
    nowPlayingFileName: String = "",
    onPlayCloud: (TorBoxClient.TorBoxItem) -> Unit,
    onBack: () -> Unit
) {
    val pagePad = pagePadding()
    val sorted = remember(episodes) {
        episodes.sortedWith(compareBy<TorBoxClient.TorBoxItem> { tb ->
            val m = episodeNumber.find(tb.name)
            (m?.groupValues?.get(1)?.toIntOrNull() ?: 99) * 1000 +
                (m?.groupValues?.get(2)?.toIntOrNull() ?: 999)
        })
    }
    fun episodeLabel(ep: TorBoxClient.TorBoxItem): String =
        ep.name.substringAfterLast('/').substringBeforeLast('.')
            .replace(episodeNumber, "")
            .replace(Regex("""[._]+"""), " ")
            .trim(' ', '-', '.', '_')
    fun episodeBadge(ep: TorBoxClient.TorBoxItem): String {
        val m = episodeNumber.find(ep.name)
        return if (m != null) "S%02dE%02d".format(m.groupValues[1].toInt(), m.groupValues[2].toInt()) else "▶"
    }
    val playingEpisode = sorted.firstOrNull { it.name == nowPlayingFileName }
    val seasonOf: (TorBoxClient.TorBoxItem) -> Int? = { ep ->
        episodeNumber.find(ep.name)?.groupValues?.get(1)?.toIntOrNull()
    }
    val seasons = remember(sorted) { sorted.mapNotNull { seasonOf(it) }.distinct().sorted() }
    val unlistedEps = remember(sorted) { sorted.filter { seasonOf(it) == null } }
    var selectedSeason by remember(showTitle) { mutableStateOf<String>("all") }
    val displayed = remember(sorted, selectedSeason) {
        when (selectedSeason) {
            "all" -> sorted
            "unlisted" -> unlistedEps
            else -> sorted.filter { seasonOf(it) == selectedSeason.removePrefix("s").toIntOrNull() }
        }
    }
    LazyColumn(
        Modifier.fillMaxSize().background(BackgroundBlack),
        contentPadding = PaddingValues(start = pagePad, end = pagePad, top = 24.dp, bottom = 48.dp)
    ) {
        item {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 20.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                Text(
                    "← Back", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.tvFocusBorder().tvClickable(onBack).padding(8.dp)
                )
                if (posterUrl.isNotBlank()) {
                    AsyncImage(
                        posterUrl, null,
                        Modifier.width(110.dp).height(160.dp),
                        contentScale = ContentScale.Crop
                    )
                }
                Column(Modifier.weight(1f)) {
                    Text(showTitle, color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "${displayed.size} cloud episode${if (displayed.size == 1) "" else "s"}  ·  White border = selected",
                        color = TextSecondary, fontSize = 14.sp, modifier = Modifier.padding(top = 8.dp)
                    )
                    if (playingEpisode != null) {
                        Text(
                            "NOW PLAYING: ${episodeBadge(playingEpisode)} ${episodeLabel(playingEpisode)}",
                            color = Color(0xFFFF5252), fontSize = 15.sp, fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(top = 8.dp)
                        )
                    }
                }
            }
        }
        item {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val keys = buildList {
                    add("all")
                    seasons.forEach { add("s$it") }
                    if (unlistedEps.isNotEmpty()) add("unlisted")
                }
                keys.forEach { k ->
                    val on = k == selectedSeason
                    val label = when (k) {
                        "all" -> "All"
                        "unlisted" -> "Unlisted"
                        else -> "Season ${k.removePrefix("s")}"
                    }
                    Box(
                        Modifier.tvFocusBorder().tvClickable { selectedSeason = k }
                            .background(
                                if (on) Color(0xFF2A2A32) else Color(0xFF1C1C22),
                                RoundedCornerShape(6.dp)
                            )
                            .padding(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Text(
                            label,
                            color = if (on) Color.White else Color(0xFFB3B3B3),
                            fontSize = 15.sp
                        )
                    }
                }
            }
        }
        items(displayed, key = { "${it.cardId}-${it.id}" }) { ep ->
            val badge = episodeBadge(ep)
            val epLabel = episodeLabel(ep)
            val playing = playingEpisode?.name == ep.name
            TvFocusCard(
                modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
                onClick = { onPlayCloud(ep) }
            ) { focused ->
                Row(
                    Modifier.fillMaxWidth()
                        .background(if (playing) Color(0xFF3A1C1C) else Color(0xFF1C1C22))
                        // Persistent thick white border marks the episode that is
                        // playing; TvFocusCard adds the same border on D-pad focus.
                        .border(
                            width = if (playing || focused) 4.dp else 0.dp,
                            color = Color.White,
                            shape = RoundedCornerShape(8.dp)
                        )
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(badge, color = if (playing) Color(0xFFFF5252) else Color(0xFFE50914),
                        fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(76.dp))
                    Text(epLabel, color = Color.White, fontSize = 16.sp, modifier = Modifier.weight(1f))
                    Text(
                        if (playing) "▶ PLAYING" else "▶",
                        color = if (playing) Color(0xFFFF5252) else TextSecondary,
                        fontSize = 14.sp, fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

/** D-pad friendly search (TV on-screen keyboard appears when the field is focused). */
@Composable
fun SearchScreen(
    viewModel: LibraryViewModel,
    torboxItems: List<TorBoxClient.TorBoxItem> = emptyList(),
    onOpenDetails: (MediaItemEntity) -> Unit
) {
    val all by viewModel.allItems.collectAsState()
    var query by remember { mutableStateOf("") }
    val results = remember(query, all) {
        if (query.isBlank()) all
        else all.filter {
            it.title.contains(query, ignoreCase = true) ||
                it.fileName.contains(query, ignoreCase = true) ||
                it.episodeTitle.contains(query, ignoreCase = true)
        }
    }
    val tvResults = results.filter { it.isTv }
    val movieResults = results.filter { !it.isTv }
    val display = groupedShows(tvResults) + distinctMovies(movieResults)
    val pagePad = pagePadding()

    Column(Modifier.fillMaxSize().background(BackgroundBlack)) {
        Text(
            "Search", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(start = pagePad, top = 32.dp, bottom = 14.dp)
        )
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Search movies & shows…", color = TextSecondary) },
            singleLine = true,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                focusedBorderColor = Color.White, unfocusedBorderColor = Color(0xFF555555),
                focusedContainerColor = Color(0xFF1C1C22), unfocusedContainerColor = Color(0xFF1C1C22)
            ),
            modifier = Modifier.padding(start = pagePad, end = pagePad).fillMaxWidth()
        )
        if (display.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No matches. Try another title.", color = TextSecondary, fontSize = 17.sp)
            }
        } else {
            PosterGrid(display = display, torboxItems = torboxItems, topPadding = 24.dp, onOpenDetails = onOpenDetails, onPlayCloud = {})
        }
    }
}
