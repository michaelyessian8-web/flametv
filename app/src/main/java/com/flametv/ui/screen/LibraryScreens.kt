package com.flametv.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flametv.data.database.MediaItemEntity
import com.flametv.data.network.TorBoxClient
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.component.PosterCard
import com.flametv.ui.groupedShows
import com.flametv.ui.distinctMovies
import com.flametv.ui.pagePadding
import com.flametv.ui.theme.BackgroundBlack
import com.flametv.ui.theme.TextSecondary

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
    topPadding: androidx.compose.ui.unit.Dp = 0.dp,
    onOpenDetails: (MediaItemEntity) -> Unit,
    onPlayCloud: (TorBoxClient.TorBoxItem) -> Unit = {}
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
                                val tb = torboxItems.firstOrNull {
                                    -(if (it.cardId != 0) it.cardId else it.id) == item.id
                                }
                                if (tb != null) onPlayCloud(tb) else onOpenDetails(item)
                            } else onOpenDetails(item)
                        })
                    }
                }
            }
        }
    }
}

/** Movies / TV Shows library - adaptive poster grid. */
private fun normalizeShowTitle(raw: String): String =
    raw.replace(Regex("""\s*[\(\[]\s*(?:19|20)\d{2}\s*[\)\]]\s*$"""), "")
        .replace(Regex("""\s+"""), " ")
        .trim()
        .lowercase()

@Composable
fun LibraryScreen(
    title: String,
    items: List<MediaItemEntity>,
    isShows: Boolean,
    torboxItems: List<TorBoxClient.TorBoxItem> = emptyList(),
    onOpenDetails: (MediaItemEntity) -> Unit,
    onPlayCloud: (TorBoxClient.TorBoxItem) -> Unit = {}
) {
    // Merge TorBox cloud titles into the library display so there's no
    // separate tab. Convert cloud items to MediaItemEntity (negative ids
    // to avoid colliding with real rows).
    val cloudAsItems = torboxItems.map { tb ->
        val cleanTitle = tb.displayTitle.ifBlank { tb.name }
        val parsed = com.flametv.data.parser.TorrentFilenameParser.parse(tb.name)
        MediaItemEntity(
            id = -(if (tb.cardId != 0) tb.cardId else tb.id),
            url = "",
            fileName = tb.name,
            title = cleanTitle,
            isTv = parsed.isTv || Regex("""S\d{1,2}E\d{1,2}""", RegexOption.IGNORE_CASE).containsMatchIn(cleanTitle),
            posterUrl = tb.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" } ?: "",
            tmdbId = null
        )
    }
    val baseDisplay = if (isShows) groupedShows(items.filter { it.isTv }) else distinctMovies(items)
    val cloudFiltered = cloudAsItems.filter { ci ->
        if (isShows) ci.isTv else !ci.isTv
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
    val display = baseDedup + cloudDedup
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
            PosterGrid(display = display, torboxItems = torboxItems, onOpenDetails = onOpenDetails, onPlayCloud = onPlayCloud)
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
