package com.flametv.ui.screen

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flametv.server.DirectLink

private val RemoteBg = Color(0xFF121212)
private val RemoteBtn = Color(0xFF2A2A2A)
private val RemoteAccent = Color(0xFF4CAF50)

@Composable
fun RemoteScreen() {
    val context = LocalContext.current
    Column(
        Modifier.fillMaxSize().background(RemoteBg).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("TV Remote", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text("Controls the TV player", color = Color(0xFFA8A8B5), fontSize = 13.sp)

        // D-pad
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            RemoteButton("▲ Up", context) { sendCmd(context, "up") }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                RemoteButton("◀ Left", context) { sendCmd(context, "left") }
                RemoteButton("OK", context) { sendCmd(context, "ok") }
                RemoteButton("Right ▶", context) { sendCmd(context, "right") }
            }
            RemoteButton("▼ Down", context) { sendCmd(context, "down") }
        }

        // Playback controls
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RemoteButton("⏮ Rewind", context) { sendCmd(context, "rewind") }
            RemoteButton("⏯ Play/Pause", context) { sendCmd(context, "play") }
            RemoteButton("Forward ⏭", context) { sendCmd(context, "forward") }
        }

        // Volume
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RemoteButton("🔊 Vol +", context) { sendCmd(context, "volup") }
            RemoteButton("🔇 Vol -", context) { sendCmd(context, "voldown") }
            RemoteButton("⏹ Stop", context) { sendCmd(context, "stop") }
        }

        // Seek
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RemoteButton("⏪ -30s", context) { sendCmd(context, "seekback") }
            RemoteButton("⏩ +30s", context) { sendCmd(context, "seekfwd") }
        }
    }
}

@Composable
private fun RemoteButton(label: String, context: Context, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(containerColor = RemoteBtn, contentColor = Color.White),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.padding(4.dp)
    ) {
        Text(label, fontSize = 14.sp)
    }
}

private fun sendCmd(context: Context, cmd: String) {
    DirectLink.sendCast(context.applicationContext, """{"cmd":"ctl","op":"$cmd","ms":0}""")
}
