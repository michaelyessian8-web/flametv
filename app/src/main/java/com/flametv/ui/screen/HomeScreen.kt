package com.flametv.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import coil.compose.AsyncImage
import com.flametv.data.database.MediaItemEntity
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.component.MediaCard
import com.flametv.ui.component.SectionTitle
import com.flametv.ui.groupedShows
import com.flametv.ui.isCompactWidth
import com.flametv.ui.pagePadding
import com.flametv.ui.tvActivate
import com.flametv.ui.theme.BackgroundBlack

@Composable
fun HomeScreen(
    viewModel: LibraryViewModel,
    onOpenDetails: (MediaItemEntity) -> Unit,
    onPlay: (MediaItemEntity) -> Unit
) {
    val continueWatching by viewModel.continueWatching.collectAsState()
    val recentlyAdded by viewModel.recentlyAdded.collectAsState()
    val movies by viewModel.movies.collectAsState()
    val episodes by viewModel.episodes.collectAsState()

    val hero = continueWatching.firstOrNull() ?: recentlyAdded.firstOrNull()
    val pagePad = pagePadding()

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
                            "Open “Server Setup” in the left rail, enter your free LAN server URL, then Sync.",
                            color = Color(0xFFB3B3B3), fontSize = 16.sp,
                            modifier = Modifier.padding(top = 12.dp)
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
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(16.dp)
                ) {
                    items(continueWatching, key = { "cw-${it.id}" }) { item ->
                        // Poster tap opens the detail page (like every other
                        // row); the hero Play button stays the direct-play path.
                        MediaCard(item = item, onClick = { onOpenDetails(item) })
                    }
                }
            }
        }

        if (recentlyAdded.isNotEmpty()) {
            item { SectionTitle("Recently Added") }
            item {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = pagePad),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(16.dp)
                ) {
                    items(recentlyAdded.take(20), key = { "ra-${it.id}" }) { item ->
                        MediaCard(item = item, onClick = { onOpenDetails(item) })
                    }
                }
            }
        }

        if (movies.isNotEmpty()) {
            item { SectionTitle("Movies") }
            item {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = pagePad),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(16.dp)
                ) {
                    items(movies, key = { "mv-${it.id}" }) { item ->
                        MediaCard(item = item, onClick = { onOpenDetails(item) })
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
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(16.dp)
                ) {
                    items(shows, key = { "tv-${it.showKey}" }) { item ->
                        MediaCard(
                            item = item,
                            subtitleOverride = if (item.year != null) "${item.year}" else "TV Series",
                            onClick = { onOpenDetails(item) }
                        )
                    }
                }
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
            androidx.compose.foundation.layout.Row(
                Modifier.padding(top = 20.dp),
                horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(14.dp)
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
