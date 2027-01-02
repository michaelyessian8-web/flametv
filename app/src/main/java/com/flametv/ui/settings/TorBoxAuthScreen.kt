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
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.focus.FocusRequester
import com.flametv.ui.component.FocusOnEntry
import com.flametv.ui.component.TvButton

@Composable
fun TorBoxAuthScreen(
    viewModel: LibraryViewModel,
    onBack: () -> Unit
) {
    val state by viewModel.torboxAuthState.collectAsState()
    val settings by viewModel.settings.collectAsState()
    var keyInput by remember(settings.torboxApiKey) { mutableStateOf(settings.torboxApiKey) }
    var showDeviceCode by remember { mutableStateOf(false) }
    val saveFocus = remember { FocusRequester() }
    val generateFocus = remember { FocusRequester() }
    val startFocus = remember { FocusRequester() }
    val cancelFocus = remember { FocusRequester() }
    val retryFocus = remember { FocusRequester() }
    val backFocus = remember { FocusRequester() }
    LaunchedEffect(showDeviceCode, state) {
        kotlinx.coroutines.delay(250)
        runCatching {
            when {
                showDeviceCode && state is TorBoxAuthState.WaitingForUser -> cancelFocus.requestFocus()
                showDeviceCode && state is TorBoxAuthState.Error -> retryFocus.requestFocus()
                showDeviceCode && state is TorBoxAuthState.Starting -> startFocus.requestFocus()
                else -> saveFocus.requestFocus()
            }
        }
    }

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

            TvButton(
                "Save API Key",
                onClick = { viewModel.saveTorboxKey(keyInput) },
                containerColor = FlameRed,
                contentColor = Color.White,
                height = 48.dp,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                focusRequester = saveFocus
            )

            if (settings.torboxApiKey.isNotBlank()) {
                Text("✅ API key saved (${settings.torboxApiKey.take(8)}…)", color = Color(0xFF4CAF50), fontSize = 14.sp)
            }

            Spacer(Modifier.height(16.dp))

            // Server auth token: generate one to use for remote (internet)
            // access. Copy it to the Debian host's FLAMETV_AUTH_TOKEN env var.
            if (settings.serverAuthToken.isNotBlank()) {
                Text("Server auth token saved (${settings.serverAuthToken.take(8)}…)", color = Color(0xFF4CAF50), fontSize = 14.sp)
            }
            TvButton(
                "Generate Token",
                onClick = { viewModel.generateServerAuthToken() },
                containerColor = Color(0xFF2A2A32),
                contentColor = Color.White,
                height = 40.dp,
                fontSize = 14.sp,
                focusRequester = generateFocus
            )
            if (settings.serverAuthToken.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text("Set this on the server:", color = TextSecondary, fontSize = 14.sp)
                Text("FLAMETV_AUTH_TOKEN=" + settings.serverAuthToken, color = Color.White, fontSize = 14.sp)
            }

            Spacer(Modifier.height(8.dp))

            TvButton(
                if (showDeviceCode) "Hide device-code flow" else "Use device-code flow instead",
                onClick = { showDeviceCode = !showDeviceCode },
                containerColor = Color(0xFF2A2A32),
                contentColor = Color.White,
                height = 40.dp,
                fontSize = 14.sp
            )

            if (showDeviceCode) {
                when (state) {
                    is TorBoxAuthState.Idle -> {
                        TvButton(
                            "Start device code flow",
                            onClick = { viewModel.startTorBoxAuth() },
                            containerColor = Color(0xFF2A2A32),
                            contentColor = Color.White,
                            height = 40.dp,
                            fontSize = 14.sp,
                            focusRequester = startFocus
                        )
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
                        TvButton(
                            "Cancel",
                            onClick = { viewModel.cancelTorBoxAuth() },
                            containerColor = Color(0xFF6D6D6E),
                            contentColor = Color.White,
                            height = 40.dp,
                            fontSize = 14.sp,
                            focusRequester = cancelFocus
                        )
                    }
                    is TorBoxAuthState.Authenticated -> {
                        val s = state as TorBoxAuthState.Authenticated
                        Text("✅ Authenticated!", color = Color(0xFF4CAF50), fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        Text("Key: ${s.token.take(8)}…", color = TextSecondary, fontSize = 14.sp)
                    }
                    is TorBoxAuthState.Error -> {
                        val s = state as TorBoxAuthState.Error
                        Text("Error: ${s.message}", color = Color(0xFFFF5252), fontSize = 16.sp)
                        TvButton(
                            "Retry",
                            onClick = { viewModel.startTorBoxAuth() },
                            containerColor = FlameRed,
                            contentColor = Color.White,
                            height = 40.dp,
                            fontSize = 14.sp,
                            focusRequester = retryFocus
                        )
                    }
                }
            }

            Spacer(Modifier.height(16.dp))
            TvButton(
                "Back",
                onClick = onBack,
                containerColor = Color(0xFF2A2A32),
                contentColor = Color.White,
                height = 40.dp,
                fontSize = 14.sp,
                focusRequester = backFocus
            )
        }
    }
}