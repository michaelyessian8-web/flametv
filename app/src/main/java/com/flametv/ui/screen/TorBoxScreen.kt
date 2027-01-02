package com.flametv.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.flametv.data.database.MediaItemEntity
import com.flametv.data.network.TorBoxClient
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.component.TvButton
import com.flametv.ui.component.TvFocusRow
import com.flametv.ui.theme.BackgroundBlack
import com.flametv.ui.theme.TextSecondary
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
fun TorBoxScreen(
    viewModel: LibraryViewModel,
    onPlay: (MediaItemEntity) -> Unit,
    onBack: () -> Unit
) {
    val settings by viewModel.settings.collectAsState()
    val apiKey = settings.torboxApiKey.ifBlank { com.flametv.BuildConfig.TORBOX_API_KEY }
    val tmdbKey = settings.tmdbApiKey
    val refreshKey = settings.torboxRefreshKey
    var items by remember { mutableStateOf<List<TorBoxClient.TorBoxItem>>(emptyList()) }
    var posterPaths by remember { mutableStateOf<Map<Int, String>>(emptyMap()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }

    LaunchedEffect(apiKey, refreshKey) {
        if (apiKey.isBlank()) {
            error = "Set TorBox API key in Settings first."
            return@LaunchedEffect
        }
        loading = true
        error = ""
        try {
            items = withContext(Dispatchers.IO) { TorBoxClient.getLibrary(apiKey) }
            // Fetch TMDB poster paths for each item
            val posters = mutableMapOf<Int, String>()
            if (tmdbKey.isNotEmpty()) {
                items.forEach { item ->
                    val poster = TorBoxClient.tmdbPosterPath(tmdbKey, item.name)
                    if (poster != null) posters[item.id] = poster
                }
            }
            posterPaths = posters.toMap()
        } catch (e: Exception) {
            error = e.message ?: "Failed to load TorBox library"
        } finally {
            loading = false
        }
    }

    val backFocus = remember { FocusRequester() }
    val firstItemFocus = remember { FocusRequester() }
    LaunchedEffect(apiKey, items.size, loading, error) {
        if (loading || apiKey.isBlank()) return@LaunchedEffect
        kotlinx.coroutines.delay(300)
        runCatching {
            if (error.isBlank() && items.isNotEmpty() && items[0].isReady) {
                firstItemFocus.requestFocus()
            } else {
                backFocus.requestFocus()
            }
        }
    }

    Box(Modifier.fillMaxSize().background(BackgroundBlack).padding(24.dp)) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("TorBox Cloud", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                TvButton(
                    "←  Back",
                    onClick = onBack,
                    containerColor = Color(0xFF6D6D6E).copy(alpha = 0.7f),
                    contentColor = Color.White,
                    height = 48.dp,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold,
                    focusRequester = backFocus
                )
            }
            Spacer(Modifier.height(12.dp))
            when {
                apiKey.isBlank() -> Text("No TorBox API key configured. Add it in Settings.", color = TextSecondary, fontSize = 16.sp)
                loading -> Text("Loading TorBox library…", color = TextSecondary, fontSize = 16.sp)
                error.isNotBlank() -> Text(error, color = Color(0xFFFF5252), fontSize = 16.sp)
                items.isEmpty() -> Text("No torrents found in TorBox cloud.", color = TextSecondary, fontSize = 16.sp)
                else -> LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(items.size) { index ->
                        val item = items[index]
                        Column(Modifier.fillMaxWidth().background(Color(0xFF1A1A22)).padding(12.dp)) {
                            // Poster + title row; pressing plays the first file (or the zip).
                            TvFocusRow(
                                onClick = {
                                    val url = if (item.files.isNotEmpty()) {
                                        TorBoxClient.playbackUrl(apiKey, item.id, item.files[0].id)
                                    } else {
                                        TorBoxClient.playbackUrlZip(apiKey, item.id)
                                    }
                                    onPlay(
                                        MediaItemEntity(
                                            url = url,
                                            fileName = if (item.files.isNotEmpty()) item.files[0].name else item.name,
                                            title = item.name
                                        )
                                    )
                                },
                                enabled = item.isReady,
                                modifier = Modifier.fillMaxWidth(),
                                focusRequester = if (index == 0) firstItemFocus else null
                            ) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    val posterUrl = posterPaths[item.id]?.let { "https://image.tmdb.org/t/p/w200$it" }
                                    if (posterUrl != null) {
                                        AsyncImage(
                                            model = posterUrl,
                                            contentDescription = null,
                                            modifier = Modifier
                                                .size(64.dp)
                                                .clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp)),
                                            contentScale = ContentScale.Crop
                                        )
                                    } else {
                                        Box(
                                            Modifier.size(64.dp).background(Color(0xFF2A2A3A)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Text("?", color = Color(0xFF8E8E8E), fontSize = 20.sp)
                                        }
                                    }
                                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                        Text(item.name, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 2)
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            text = when {
                                                item.downloadState == "cached" -> "Cached · Ready to stream"
                                                item.isReady -> "Downloaded · Ready to stream"
                                                item.downloadState == "uploading" -> "Uploading"
                                                item.downloadState == "paused" -> "Paused"
                                                item.downloadState == "downloading" -> "Downloading"
                                                item.downloadState == "queued" -> "Queued"
                                                item.downloadState.isNotEmpty() -> item.downloadState.capitalize()
                                                else -> "Unknown status"
                                            },
                                            color = Color(0xFF8E8E8E), fontSize = 12.sp
                                        )
                                    }
                                }
                            }
                            Spacer(Modifier.height(8.dp))

                            // Action buttons
                            if (item.isReady) {
                                if (item.files.isNotEmpty()) {
                                    item.files.forEach { f ->
                                        TvButton(
                                            "▶  ${f.name}",
                                            onClick = {
                                                val url = TorBoxClient.playbackUrl(apiKey, item.id, f.id)
                                                onPlay(MediaItemEntity(url = url, fileName = f.name, title = item.name))
                                            },
                                            modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                            containerColor = Color(0xFF2A2A3A),
                                            contentColor = Color(0xFF4CAF50),
                                            fontSize = 14.sp
                                        )
                                    }
                                } else {
                                    TvButton(
                                        "▶  ${item.name} (zip)",
                                        onClick = {
                                            val url = TorBoxClient.playbackUrlZip(apiKey, item.id)
                                            onPlay(MediaItemEntity(url = url, fileName = item.name, title = item.name))
                                        },
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                        containerColor = Color(0xFF2A2A3A),
                                        contentColor = Color(0xFF4CAF50),
                                        fontSize = 14.sp
                                    )
                                }
                            } else {
                                // Queued/downloading items: add to TorBox download queue.
                                TvButton(
                                    "⬇  Add to TorBox Download",
                                    onClick = {
                                        val magnet = item.hash.takeIf { it.isNotEmpty() }?.let { "magnet:?xt=urn:btih:$it" }
                                        if (magnet != null) {
                                            val newId = TorBoxClient.addMagnet(apiKey, magnet)
                                            if (newId != null) {
                                                viewModel.refreshTorBox()
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    containerColor = Color(0xFF2A2A3A),
                                    contentColor = Color(0xFFFFA726),
                                    fontSize = 14.sp
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}