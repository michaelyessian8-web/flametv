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
    val settings by viewModel.preferences.settings.collectAsState()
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
                        Column(Modifier.fillMaxWidth().background(Color(0xFF1A1A22)).padding(12.dp)) {
                            Text(item.name, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                            item.files.forEach { f ->
                                Text(
                                    "  ▶ ${f.name}",
                                    color = Color(0xFF4CAF50),
                                    fontSize = 14.sp,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            val url = TorBoxClient.playbackUrl(apiKey, item.id, f.id)
                                            onPlay(MediaItemEntity(url = url, fileName = f.name, title = item.name))
                                        }
                                        .padding(vertical = 4.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}