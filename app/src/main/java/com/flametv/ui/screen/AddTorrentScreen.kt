package com.flametv.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flametv.automation.DeviceRole
import com.flametv.ui.tvActivate
import com.flametv.ui.theme.BackgroundBlack
import com.flametv.ui.theme.FlameRed
import com.flametv.ui.theme.SurfaceDark
import com.flametv.ui.theme.TextSecondary
import com.flametv.ui.LibraryViewModel

/**
 * Add torrent / magnet link screen.
 *
 * Phone/tablet only: a TV running the same APK can browse the library but
 * never writes download requests. Pasted magnet links (or torrent URLs) are
 * handed to LibraryViewModel.requestMagnet(), which the Termux helper
 * (server-tools/download_requests.py) resolves into a Transmission download.
 */
@Composable
fun AddTorrentScreen(viewModel: LibraryViewModel) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val canRequest = remember(context) { DeviceRole.canManageDownloads(context) }

    val requested by viewModel.requestedKeys.collectAsState()
    val message by viewModel.requestMessage.collectAsState()
    var magnetTitle by remember { mutableStateOf("") }
    var magnetLink by remember { mutableStateOf("") }

    LazyColumn(
        Modifier.fillMaxSize().background(BackgroundBlack),
        contentPadding = PaddingValues(bottom = 44.dp)
    ) {
        item {
            Column(
                Modifier.padding(start = 16.dp, end = 16.dp, top = 32.dp)
            ) {
                Text(
                    "Add Torrent / Magnet",
                    color = Color.White,
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    "Paste a magnet link (magnet:?…) or a .torrent URL. " +
                        "The phone's Termux helper will queue it in Transmission " +
                        "and download straight into your library folder.",
                    color = TextSecondary,
                    fontSize = 14.sp,
                    lineHeight = 20.sp
                )
            }
        }
        if (canRequest) {
            item {
                Column(
                    Modifier.fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, top = 18.dp)
                        .background(SurfaceDark, RoundedCornerShape(12.dp))
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        "Download queue (phone automation)",
                        color = Color.White,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "${requested.size} request(s) queued",
                        color = Color(0xFF8BC34A),
                        fontSize = 13.sp
                    )
                    if (message.isNotBlank()) {
                        Text(message, color = Color.White, fontSize = 13.sp)
                    }
                    OutlinedTextField(
                        value = magnetTitle,
                        onValueChange = { magnetTitle = it },
                        placeholder = { Text("Title (optional)", color = TextSecondary) },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = Color.White,
                            unfocusedBorderColor = Color(0xFF555555),
                            focusedContainerColor = Color(0xFF1C1C22),
                            unfocusedContainerColor = Color(0xFF1C1C22),
                            cursorColor = Color.White
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = magnetLink,
                        onValueChange = { magnetLink = it },
                        placeholder = { Text("magnet:?… or https://…/file.torrent", color = TextSecondary) },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = Color.White,
                            unfocusedTextColor = Color.White,
                            focusedBorderColor = Color.White,
                            unfocusedBorderColor = Color(0xFF555555),
                            focusedContainerColor = Color(0xFF1C1C22),
                            unfocusedContainerColor = Color(0xFF1C1C22),
                            cursorColor = Color.White
                        ),
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = { viewModel.requestMagnet(magnetTitle, magnetLink) },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = FlameRed,
                            contentColor = Color.White
                        ),
                        modifier = Modifier.height(46.dp)
                            .tvActivate { viewModel.requestMagnet(magnetTitle, magnetLink) }
                    ) {
                        Text(
                            "Add magnet / torrent link",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}
