package com.flametv.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    val apiKey = settings.torboxApiKey
    var items by remember { mutableStateOf<List<TorBoxClient.TorBoxItem>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }

    LaunchedEffect(apiKey) {
        if (apiKey.isBlank()) { error = "Set TorBox API key in Settings first."; return@LaunchedEffect }
        loading = true
        error = ""
        try {
            items = withContext(Dispatchers.IO) { TorBoxClient.getLibrary(apiKey) }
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
                items.isEmpty() -> Text("No cached videos found in TorBox.", color = TextSecondary, fontSize = 16.sp)
                else -> LazyColumn(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(items) { item ->
                        var expanded by remember { mutableStateOf(false) }
                        Column(Modifier.fillMaxWidth().background(Color(0xFF1A1A22)).padding(12.dp)) {
                            Row(
                                Modifier.fillMaxWidth().clickable { expanded = !expanded },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(item.name, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                                Text(if (expanded) "▲" else "▼", color = TextSecondary, fontSize = 14.sp)
                            }
                            if (expanded) {
                                Spacer(Modifier.height(8.dp))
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
                            }
                        }
                    }
                }
            }
        }
    }
}