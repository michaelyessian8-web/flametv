package com.flametv.player

import android.app.Activity
import android.content.Context
import android.view.KeyEvent
import android.util.Log
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.player.PlayerOptionsSheet
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.concurrent.interval
import kotlin.concurrent.scheduleAtFixedRate

/**
 * TV-side remote-control bridge.
 *
 * Long-polls the FlameServer host at http://<host>:8000/api/remote/poll for
 * commands pushed by the phone app (POST /api/remote/send) and dispatches
 * them:
 *   - navigation (up/down/left/right/ok/back/home/menu) -> real KeyEvents
 *     injected through Activity.dispatchKeyEvent, so every Compose screen
 *     (poster grids, episode picker, options sheet) responds to the cursor.
 *   - playback (play/pause/seek/stop/volup/voldown) -> the existing
 *     LibraryViewModel.remoteCtl flow consumed by PlayerScreen.
 *
 * Runs only on TVs; uses the same AppNet/PrivateHosts routing as the rest of
 * the app, so it works on the FlameServer-Direct hotspot, LAN, and Wi-Fi
 * Direct without a new port or port-forward.
 */
class RemoteBridge(
    private val context: Context,
    private val activity: Activity?,
    private val viewModel: LibraryViewModel,
    private val serverBase: String
) {
    private val TAG = "RemoteBridge"

    private var job: Job? = null
    private var since = 0L
    private var running = false

    fun start() {
        if (running) return
        running = true
        since = 0L
        val scope = CoroutineScope(Dispatchers.IO)
        job = scope.launch {
            while (running) {
                try {
                    val (cmds, newSeq) = pollSince(since)
                    since = newSeq
                    for (c in cmds) {
                        withContext(Dispatchers.Main) {
                            dispatch(c)
                        }
                    }
                } catch (e: Exception) {
                    Log.d(TAG, "poll error: ${e.message}")
                }
                // poll() long-waits ~25s; brief sleep avoids a tight loop on error.
                kotlin.coroutines.delay(500)
            }
        }
    }

    fun stop() {
        running = false
        job?.cancel()
        job = null
    }

    private suspend fun pollSince(since: Long): Pair<List<RemoteCommand>, Long> = withContext(Dispatchers.IO) {
        val url = "$serverBase/api/remote/poll?since=${URLEncoder.encode(since.toString(), "UTF-8")}"
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 5000
        conn.readTimeout = 30000
        conn.requestMethod = "GET"
        val code = conn.responseCode
        if (code != 200) {
            conn.disconnect()
            return@withContext emptyList() to since
        }
        val body = conn.inputStream.bufferedReader().readText()
        conn.disconnect()
        try {
            val json = org.json.JSONObject(body)
            val seq = json.optLong("seq", since)
            val arr = json.optJSONArray("cmds")
            val cmds = mutableListOf<RemoteCommand>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    cmds.add(RemoteCommand(
                        seq = o.optLong("seq", 0),
                        cmd = o.optString("cmd", "ctl"),
                        op = o.optString("op", ""),
                        ms = o.optLong("ms", 0L)
                    ))
                }
            }
            cmds to seq
        } catch (e: Exception) {
            emptyList() to since
        }
    }

    private fun dispatch(c: RemoteCommand) {
        when (c.cmd) {
            "ctl" -> when (c.op) {
                "up", "down", "left", "right", "ok", "back", "home", "menu" ->
                    injectKey(c.op)
                "play", "pause" -> viewModel.remoteCtl.value?.let { _ ->
                    viewModel.remoteCtl.value = RemoteCtl(c.op)
                } ?: run { viewModel.remoteCtl.value = RemoteCtl(c.op) }
                "volup", "voldown" -> viewModel.remoteCtl.value = RemoteCtl(c.op)
                "seek" -> viewModel.remoteCtl.value = RemoteCtl("seek", c.ms)
                "stop" -> viewModel.remoteCtl.value = RemoteCtl("stop")
                else -> Log.d(TAG, "unknown ctl op: ${c.op}")
            }
            "cast" -> {
                // Cast (play URL on TV) is handled in MainActivity via
                // castCommand; ignore here.
            }
            else -> Log.d(TAG, "unknown cmd: ${c.cmd}")
        }
    }

    /** Inject a real key event so Compose focus navigation responds. */
    private fun injectKey(op: String) {
        val keyCode = when (op) {
            "up" -> KeyEvent.KEYCODE_DPAD_UP
            "down" -> KeyEvent.KEYCODE_DPAD_DOWN
            "left" -> KeyEvent.KEYCODE_DPAD_LEFT
            "right" -> KeyEvent.KEYCODE_DPAD_RIGHT
            "ok" -> KeyEvent.KEYCODE_DPAD_CENTER
            "back" -> KeyEvent.KEYCODE_BACK
            "home" -> KeyEvent.KEYCODE_HOME
            "menu" -> KeyEvent.KEYCODE_MENU
            else -> return
        }
        val down = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
        val up = KeyEvent(KeyEvent.ACTION_UP, keyCode)
        activity?.dispatchKeyEvent(down)
        activity?.dispatchKeyEvent(up)
    }

    /** Send a command from this device to the host (phone side). */
    fun send(cmd: String, op: String? = null, ms: Long? = null) {
        val scope = CoroutineScope(Dispatchers.IO)
        scope.launch {
            try {
                val url = "$serverBase/api/remote/send"
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 3000
                conn.readTimeout = 5000
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                val body = buildString {
                    append("""{"cmd":"$cmd"""")
                    if (op.isNotNull()) append(",").append("""op="${op}"""")
                    if (ms != null) append(",").append("""ms=${ms}""")
                    append("}")
                }
                conn.outputStream.write(body.toByteArray())
                val code = conn.responseCode
                conn.inputStream?.use { it.bufferedReader().readText() }
                conn.disconnect()
                if (code != 200) Log.d(TAG, "send failed: $code")
            } catch (e: Exception) {
                Log.d(TAG, "send error: ${e.message}")
            }
        }
    }
}

/** A single remote-control command. */
data class RemoteCommand(
    val seq: Long,
    val cmd: String,
    val op: String,
    val ms: Long = 0L
)
