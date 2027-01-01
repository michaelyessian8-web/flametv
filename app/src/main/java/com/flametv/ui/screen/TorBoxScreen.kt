package com.flametv.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.flametv.data.database.MediaItemEntity
import com.flametv.data.network.TorBoxClient
import com.flametv.data.repository.ServerSettings
import com.flametv.ui.LibraryViewModel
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

    Box(Modifier.fillMaxSize().background(BackgroundBlack).padding(24.dp)) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("TorBox Cloud", color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Button(onClick = onBack) { Text("Back") }
            }
            Spacer(Modifier.height(12.dp))
            when {
                apiKey.isBlank() -> Text("No TorBox API key configured. Add it in Settings.", color = TextSecondary, fontSize = 16.sp)
                loading -> Text("Loading TorBox library…", color = TextSecondary, fontSize = 16.sp)
                error.isNotBlank() -> Text(error, color = Color(0xFFFF5252), fontSize = 16.sp)
                items.isEmpty() -> Text("No torrents found in TorBox cloud.", color = TextSecondary, fontSize = 16.sp)
                else -> LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    items(items) { item ->
                        Column(Modifier.fillMaxWidth().background(Color(0xFF1A1A22)).padding(12.dp)) {
                            // Poster + title row
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                val posterUrl = posterPaths[item.id]?.let { "https://image.tmdb.org/t/p/w200$it" }
                                if (posterUrl != null) {
                                    AsyncImage(
                                        model = posterUrl,
                                        contentDescription = null,
                                        modifier = Modifier
                                            .size(64.dp)
                                            .clip(androidx.compose.foundation.shape.RoundedCornerShape(8.dp)),
                                        contentScale = androidx.compose.ui.layout.ContentScale.Crop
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
                            Spacer(Modifier.height(8.dp))

                            // Action buttons
                            if (item.isReady) {
                                if (item.files.isNotEmpty()) {
                                    item.files.forEach { f ->
                                        Button(
                                            onClick = {
                                                val url = TorBoxClient.playbackUrl(apiKey, item.id, f.id)
                                                onPlay(MediaItemEntity(url = url, fileName = f.name, title = item.name))
                                            },
                                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).height(48.dp),
                                            colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                                                containerColor = Color(0xFF2A2A3A),
                                                contentColor = Color(0xFF4CAF50)
                                            )
                                        ) {
                                            Text("▶ ${f.name}", fontSize = 14.sp, maxLines = 1)
                                        }
                                    }
                                } else {
                                    Button(
                                        onClick = {
                                            val url = TorBoxClient.playbackUrlZip(apiKey, item.id)
                                            onPlay(MediaItemEntity(url = url, fileName = item.name, title = item.name))
                                        },
                                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).height(48.dp),
                                        colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                                            containerColor = Color(0xFF2A2A3A),
                                            contentColor = Color(0xFF4CAF50)
                                        )
                                    ) {
                                        Text("▶ ${item.name} (zip)", fontSize = 14.sp, maxLines = 1)
                                    }
                                }
                            } else {
                                // Queued/downloading items: add to TorBox download queue.
                                Button(
                                    onClick = {
                                        val magnet = item.hash.takeIf { it.isNotEmpty() }?.let { "magnet:?xt=urn:btih:$it" }
                                        if (magnet != null) {
                                            val newId = TorBoxClient.addMagnet(apiKey, magnet)
                                            if (newId != null) {
                                                viewModel.refreshTorBox()
                                            }
                                        }
                                    },
                                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).height(48.dp),
                                    colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                                        containerColor = Color(0xFF2A2A3A),
                                        contentColor = Color(0xFFFFA726)
                                    )
                                ) {
                                    Text("⬇ Add to TorBox Download", fontSize = 14.sp, maxLines = 1)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
