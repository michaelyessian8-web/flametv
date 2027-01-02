package com.flametv.ui.screen

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flametv.ui.LibraryViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.net.HttpURLConnection
import java.net.URL
import androidx.compose.ui.focus.FocusRequester
import com.flametv.ui.component.FocusOnEntry
import com.flametv.ui.component.TvButton

private val RemoteBg = Color(0xFF121212)
private val RemoteBtn = Color(0xFF2A2A2A)
private val RemoteAccent = Color(0xFF4CAF50)

@Composable
fun RemoteScreen(viewModel: LibraryViewModel) {
    val context = LocalContext.current
    val settings by viewModel.settings.collectAsState()
    val serverBase = settings.serverUrl.trimEnd('/')
    var status by remember { mutableStateOf("") }
    val okFocus = remember { FocusRequester() }
    FocusOnEntry(okFocus)

    fun sendCmd(op: String) {
        status = "Sending $op…"
        Handler(Looper.getMainLooper()).postDelayed({ status = "" }, 1200)
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (serverBase.isBlank()) {
                    status = "No server URL set"
                    return@launch
                }
                val url = "$serverBase/api/remote/send"
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 4000
                conn.readTimeout = 6000
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val body = """{"cmd":"ctl","op":"$op"}"""
                conn.outputStream.write(body.toByteArray())
                val code = conn.responseCode
                conn.inputStream?.use { it.bufferedReader().readText() }
                conn.disconnect()
                if (code == 200) status = "$op → TV"
                else status = "Failed ($code)"
            } catch (e: Exception) {
                status = "Error: ${e.message}"
            }
        }
    }

    Column(
        Modifier.fillMaxSize().background(RemoteBg).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("TV Remote", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text("Controls the TV over $serverBase", color = Color(0xFFA8A8B5), fontSize = 13.sp)
        if (status.isNotBlank()) {
            Text(status, color = RemoteAccent, fontSize = 13.sp,
                modifier = Modifier.padding(top = 4.dp))
        }

        // D-pad
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            RemoteButton("▲ Up", "up") { sendCmd("up") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RemoteButton("◀ Left", "left") { sendCmd("left") }
                RemoteButton("OK", "ok", focusRequester = okFocus) { sendCmd("ok") }
                RemoteButton("Right ▶", "right") { sendCmd("right") }
            }
            RemoteButton("▼ Down", "down") { sendCmd("down") }
        }

        // Playback controls (icons only)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RemoteButton("<<<", "reverse") { sendCmd("reverse") }
            RemoteButton("▶⏸", "play") { sendCmd("play") }
            RemoteButton(">>>", "forward") { sendCmd("forward") }
        }

        // Volume
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RemoteButton("🔊+", "volup") { sendCmd("volup") }
            RemoteButton("🔊-", "voldown") { sendCmd("voldown") }
            RemoteButton("⏹", "stop") { sendCmd("stop") }
        }

        // Audio track
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RemoteButton("🎵", "audio") { sendCmd("audio") }
        }
    }
}

@Composable
private fun RemoteButton(
    label: String,
    op: String,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit
) {
    TvButton(
        label,
        onClick = onClick,
        modifier = Modifier.padding(4.dp),
        containerColor = RemoteBtn,
        contentColor = Color.White,
        height = 48.dp,
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
        focusRequester = focusRequester
    )
}
