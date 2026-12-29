package com.flametv.ui.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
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
    val settings by viewModel.settings.collectAsState()
    var keyInput by remember(settings.torboxApiKey) { mutableStateOf(settings.torboxApiKey) }
    var showDeviceCode by remember { mutableStateOf(false) }

    androidx.compose.foundation.layout.Box(
        modifier = Modifier.fillMaxSize().background(BackgroundBlack).padding(32.dp)
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text("TorBox Authentication", color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.Bold)

            Text(
                "Enter your TorBox API key once. It will be saved and used for all TorBox streaming.",
                color = TextSecondary, fontSize = 16.sp, textAlign = TextAlign.Center
            )

            OutlinedTextField(
                value = keyInput,
                onValueChange = { keyInput = it },
                label = { Text("TorBox API Key") },
                visualTransformation = PasswordVisualTransformation(),
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            Button(
                onClick = { viewModel.saveTorboxKey(keyInput) },
                colors = ButtonDefaults.buttonColors(containerColor = FlameRed, contentColor = Color.White),
                modifier = Modifier.height(48.dp).tvActivate { viewModel.saveTorboxKey(keyInput) }
            ) {
                Text("Save API Key", fontSize = 16.sp, fontWeight = FontWeight.Bold)
            }

            if (settings.torboxApiKey.isNotBlank()) {
                Text("✅ API key saved (${settings.torboxApiKey.take(8)}…)", color = Color(0xFF4CAF50), fontSize = 14.sp)
            }

            Spacer(Modifier.height(16.dp))

            // Server auth token: generate one to use for remote (internet)
            // access. Copy it to the Debian host's FLAMETV_AUTH_TOKEN env var.
            if (settings.serverAuthToken.isNotBlank()) {
                Text("Server auth token saved (${settings.serverAuthToken.take(8)}…)", color = Color(0xFF4CAF50), fontSize = 14.sp)
            }
            Button(
                onClick = { viewModel.generateServerAuthToken() },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A2A32), contentColor = Color.White),
                modifier = Modifier.height(40.dp).tvActivate { viewModel.generateServerAuthToken() }
            ) {
                Text("Generate Token", fontSize = 14.sp)
            }
            if (settings.serverAuthToken.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text("Set this on the server:", color = TextSecondary, fontSize = 14.sp)
                Text("FLAMETV_AUTH_TOKEN=" + settings.serverAuthToken, color = Color.White, fontSize = 14.sp)
            }

            Spacer(Modifier.height(8.dp))

            TextButton(onClick = { showDeviceCode = !showDeviceCode }) {
                Text(if (showDeviceCode) "Hide device-code flow" else "Use device-code flow instead", color = TextSecondary, fontSize = 14.sp)
            }

            if (showDeviceCode) {
                when (state) {
                    is TorBoxAuthState.Idle -> {
                        Button(
                            onClick = { viewModel.startTorBoxAuth() },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A2A32), contentColor = Color.White),
                            modifier = Modifier.height(40.dp).tvActivate { viewModel.startTorBoxAuth() }
                        ) {
                            Text("Start device code flow", fontSize = 14.sp)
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
                        // QR code for easy scan on phone
                        val qrBitmap = remember(s.verificationUrl, s.userCode) {
                            try {
                                val writer = QRCodeWriter()
                                val matrix = writer.encode(s.verificationUrl, BarcodeFormat.QR_CODE, 256, 256)
                                val bmp = android.graphics.Bitmap.createBitmap(256, 256, android.graphics.Bitmap.Config.RGB_565)
                                for (x in 0 until 256) for (y in 0 until 256) {
                                    bmp.setPixel(x, y, if (matrix.get(x, y)) android.graphics.Color.BLACK else android.graphics.Color.WHITE)
                                }
                                bmp.asImageBitmap()
                            } catch (e: Exception) { null }
                        }
                        if (qrBitmap != null) {
                            androidx.compose.foundation.Image(
                                bitmap = qrBitmap,
                                contentDescription = "QR code",
                                modifier = Modifier.size(200.dp)
                            )
                            Spacer(Modifier.height(8.dp))
                        }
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
                    }
                    is TorBoxAuthState.Error -> {
                        val s = state as TorBoxAuthState.Error
                        Text("Error: ${s.message}", color = Color(0xFFFF5252), fontSize = 16.sp)
                        Button(
                            onClick = { viewModel.startTorBoxAuth() },
                            colors = ButtonDefaults.buttonColors(containerColor = FlameRed, contentColor = Color.White),
                            modifier = Modifier.height(40.dp).tvActivate { viewModel.startTorBoxAuth() }
                        ) {
                            Text("Retry", fontSize = 14.sp)
                        }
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