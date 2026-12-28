package com.flametv.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.TorBoxAuthState
import com.flametv.ui.theme.BackgroundBlack
import com.flametv.ui.theme.FlameRed
import com.flametv.ui.theme.TextSecondary
import com.flametv.ui.tvActivate

@Composable
fun TorBoxAuthScreen(
    viewModel: LibraryViewModel,
    onBack: () -> Unit
) {
    val state by viewModel.torboxAuthState.collectAsState()

    androidx.compose.foundation.layout.Box(
        modifier = Modifier.fillMaxSize().background(BackgroundBlack).padding(32.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("TorBox Authentication", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)

            when (state) {
                is TorBoxAuthState.Idle -> {
                    Text(
                        "Sign in to TorBox to enable debrid (direct download links for cached torrents).",
                        color = TextSecondary, fontSize = 16.sp, textAlign = TextAlign.Center
                    )
                    Button(
                        onClick = { viewModel.startTorBoxAuth() },
                        colors = ButtonDefaults.buttonColors(containerColor = FlameRed, contentColor = Color.White),
                        modifier = Modifier.height(48.dp).tvActivate { viewModel.startTorBoxAuth() }
                    ) {
                        Text("Sign in with TorBox", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                }
                is TorBoxAuthState.Starting -> {
                    Text("Starting device code flow…", color = TextSecondary, fontSize = 16.sp)
                }
                is TorBoxAuthState.WaitingForUser -> {
                    val s = state as TorBoxAuthState.WaitingForUser
                    Text("Enter this code at:", color = TextSecondary, fontSize = 16.sp)
                    Text(s.verificationUrl, color = Color.White, fontSize = 14.sp)
                    Spacer(Modifier.height(8.dp))
                    Text(s.userCode, color = FlameRed, fontSize = 48.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    Text("Waiting for you to approve…", color = TextSecondary, fontSize = 14.sp)
                    Button(
                        onClick = { viewModel.cancelTorBoxAuth() },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF6D6D6E), contentColor = Color.White),
                        modifier = Modifier.height(40.dp).tvActivate { viewModel.cancelTorBoxAuth() }
                    ) {
                        Text("Cancel", fontSize = 14.sp)
                    }
                }
                is TorBoxAuthState.Authenticated -> {
                    val s = state as TorBoxAuthState.Authenticated
                    Text("✅ Authenticated!", color = Color(0xFF4CAF50), fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    Text("Key: ${s.token.take(8)}…", color = TextSecondary, fontSize = 14.sp)
                    Button(
                        onClick = { viewModel.cancelTorBoxAuth() },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF6D6D6E), contentColor = Color.White),
                        modifier = Modifier.height(40.dp).tvActivate { viewModel.cancelTorBoxAuth() }
                    ) {
                        Text("Done", fontSize = 14.sp)
                    }
                }
                is TorBoxAuthState.Error -> {
                    val s = state as TorBoxAuthState.Error
                    Text("Error: ${s.message}", color = Color(0xFFFF5252), fontSize = 16.sp)
                    Button(
                        onClick = { viewModel.startTorBoxAuth() },
                        colors = ButtonDefaults.buttonColors(containerColor = FlameRed, contentColor = Color.White),
                        modifier = Modifier.height(48.dp).tvActivate { viewModel.startTorBoxAuth() }
                    ) {
                        Text("Retry", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            Button(
                onClick = onBack,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A2A32), contentColor = Color.White),
                modifier = Modifier.height(40.dp).tvActivate(onBack)
            ) {
                Text("Back", fontSize = 14.sp)
            }
        }
    }
}
