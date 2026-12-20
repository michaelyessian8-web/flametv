package com.flametv.ui.screen

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.flametv.automation.DeviceRole
import com.flametv.automation.DownloadRequests
import com.flametv.data.repository.ServerSettings
import com.flametv.server.DirectLink
import com.flametv.server.FlameServer
import com.flametv.server.MediaServerService
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.isCompactWidth
import com.flametv.ui.pagePadding
import com.flametv.ui.tvActivate
import com.flametv.ui.theme.BackgroundBlack
import com.flametv.ui.theme.FlameRed
import com.flametv.ui.theme.TextSecondary

/**
 * Automatic library setup - no manual server entry needed.
 *
 * FlameTV finds its server by itself (mDNS auto-discovery, persisted
 * permanently) and re-syncs the library automatically every minute and on
 * every launch. This screen shows live status and controls for the built-in
 * media server (start/stop). Manual URL entry is under "Advanced" only.
 */
@Composable
fun ServerSetupScreen(
    viewModel: LibraryViewModel,
    onOpenInternet: () -> Unit = {}
) {
    val context = LocalContext.current
    val saved by viewModel.settings.collectAsState()
    val status by viewModel.syncStatus.collectAsState()
    val syncing by viewModel.isSyncing.collectAsState()
    val libraryItems by viewModel.allItems.collectAsState()
    val updateStatus by viewModel.updateStatus.collectAsState()
    val direct by DirectLink.state.collectAsState()
    val appVersion = remember {
        try {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "?"
        } catch (e: Exception) {
            "?"
        }
    }
    val isTelevision = remember(context) { DeviceRole.isTelevision(context) }
    var queuedRequests by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        queuedRequests = runCatching {
            DownloadRequests.requests(context).size
        }.getOrDefault(0)
    }

    var serverUrl by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var tmdbKey by remember { mutableStateOf("") }
    var loaded by remember { mutableStateOf(false) }
    var showAdvanced by remember { mutableStateOf(false) }

    var serverRunning by remember { mutableStateOf(isBuiltInServerRunning(context)) }
    var hasDirectPerm by remember { mutableStateOf(DirectLink.hasPermission(context)) }
    var permissionTick by remember { mutableIntStateOf(0) }
    val hasFileAccess = remember(permissionTick) {
        Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()
    }

    LaunchedEffect(saved) {
        if (!loaded) {
            serverUrl = saved.serverUrl
            username = saved.username
            password = saved.password
            tmdbKey = saved.tmdbApiKey
            loaded = true
            // A previously saved non-prewired URL means the user configured a
            // custom server before - keep Advanced open for them. The
            // prewired canonical server (:8000, loopback or LAN/direct host)
            // is the automatic setup, so it never forces Advanced open.
            if (saved.serverUrl.isNotBlank() &&
                !saved.serverUrl.contains("127.0.0.1") &&
                !saved.serverUrl.contains(":${FlameServer.PORT}")
            ) {
                showAdvanced = true
            }
        }
    }

    // Reflect service state / permission grants made in system Settings.
    LaunchedEffect(Unit) {
        DirectLink.ensureInit(context)
        while (true) {
            serverRunning = isBuiltInServerRunning(context)
            hasDirectPerm = DirectLink.hasPermission(context)
            permissionTick++
            kotlinx.coroutines.delay(3_000)
        }
    }

    // One-time nearby-devices permission for the direct link. Granting it
    // immediately runs a reconnect so the link comes up without another tap.
    val directPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasDirectPerm = granted
        if (granted) viewModel.reconnectDirectLink()
    }

    fun effective(): ServerSettings =
        if (showAdvanced) ServerSettings(serverUrl, username, password, tmdbKey, saved.autoSkipOpening)
        else ServerSettings(saved.serverUrl, saved.username, saved.password, tmdbKey, saved.autoSkipOpening)

    val pagePad = pagePadding()
    val endPad = if (isCompactWidth()) pagePad else 220.dp

    Column(
        Modifier.fillMaxSize().background(BackgroundBlack)
            .verticalScroll(rememberScrollState())
            .padding(start = pagePad, end = endPad, top = 36.dp, bottom = 48.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("FlameTV Library", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Text(
            "Automatic - no setup needed. FlameTV finds your library server on " +
                "your Wi-Fi by itself and keeps the library updated (new downloads " +
                "appear automatically within a minute).",
            color = TextSecondary, fontSize = 15.sp, lineHeight = 22.sp
        )

        // Live status panel -------------------------------------------------
        Box(
            Modifier.fillMaxWidth()
                .background(Color(0xFF0E0E12), androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
                .padding(18.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    "Library server: " + saved.serverUrl.ifBlank { "auto-discovering on your Wi-Fi…" },
                    color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold
                )
                Text(
                    "${libraryItems.size} video(s) in library" +
                        if (syncing) " · syncing…" else "",
                    color = TextSecondary, fontSize = 14.sp
                )
                Text(status, color = Color(0xFF8BC34A), fontSize = 14.sp)
            }
        }

        // Built-in server controls -----------------------------------------
        Text(
            "Built-in server: " + if (serverRunning) "running" else "stopped",
            color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold
        )
        Text(
            "One prewired server serves everything (library incl. in-progress " +
                "titles, app updates, instant streaming) on port ${FlameServer.PORT} - " +
                "on your home Wi-Fi and over the direct link alike. The built-in " +
                "server below (port ${MediaServerService.PORT}) is only this device's " +
                "own fallback/bootstrap; other devices never need it typed in. It " +
                "starts by itself when the app opens and after reboot - start/stop " +
                "it here anytime.",
            color = TextSecondary, fontSize = 14.sp, lineHeight = 20.sp
        )
        Text(
            "Security: the server is reachable only on your home Wi-Fi/LAN " +
                "(never the internet - do not port-forward port ${FlameServer.PORT}). It is " +
                "password-protected: other FlameTV installs get a token " +
                "automatically via Wi-Fi discovery. For stronger protection, " +
                "set a Username/Password under Advanced below - that password " +
                "then protects THIS device's server too (enter the same one " +
                "on each TV), and restart the built-in server to apply it.",
            color = TextSecondary, fontSize = 13.sp, lineHeight = 19.sp
        )
        val downloadIp = remember {
            val addrs = MediaServerService.pickBindAddresses()
                .filter { !it.isLoopbackAddress }
            // Prefer the home Wi-Fi address for display; during a direct
            // (Wi-Fi Direct) session use http://192.168.49.1:8000/download.
            (addrs.firstOrNull { !it.hostAddress.startsWith("192.168.49.") }
                ?: addrs.firstOrNull())?.hostAddress ?: "127.0.0.1"
        }
        Text(
            "Put FlameTV on a TV: open http://$downloadIp:${FlameServer.PORT}/download in the " +
                "TV's browser (or the Downloader app), tap Download FlameTV.apk, " +
                "then Install. No password needed for the APK itself. During a " +
                "direct session, ${FlameServer.DIRECT_BASE}/download works too - " +
                "same server, same port, as the library and updates.",
            color = TextSecondary, fontSize = 13.sp, lineHeight = 19.sp
        )
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            Button(
                onClick = {
                    viewModel.setHostServerEnabled(true)
                    serverRunning = true
                },
                enabled = !serverRunning,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A2A32), contentColor = Color.White),
                modifier = Modifier.height(50.dp)
                    .tvActivate { viewModel.setHostServerEnabled(true); serverRunning = true }
            ) { Text("Start built-in server", fontSize = 16.sp, fontWeight = FontWeight.Bold) }

            Button(
                onClick = {
                    viewModel.setHostServerEnabled(false)
                    serverRunning = false
                },
                enabled = serverRunning,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A2A32), contentColor = Color.White),
                modifier = Modifier.height(50.dp)
                    .tvActivate { viewModel.setHostServerEnabled(false); serverRunning = false }
            ) { Text("Stop built-in server", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
        }

        // Direct link (Wi-Fi Direct phone <-> TV, no router needed;
        // internet on the TV rides the phone's HTTP proxy on :8000) --
        Text(
            "Direct link (phone ↔ TV): " + when {
                !hasDirectPerm -> "permission needed (one-time button below)"
                direct.isGroupOwner ->
                    "broadcasting ${DirectLink.GROUP_NAME} (password ${DirectLink.GROUP_PASSPHRASE}) " +
                        "at ${FlameServer.baseForHost(direct.ownerAddress ?: FlameServer.DIRECT_HOST)} - the TV can connect"
                direct.groupFormed ->
                    "connected to ${direct.ownerAddress ?: "phone"} - library + internet via the phone"
                direct.broadcasting -> "broadcast starting…"
                direct.searching -> "searching for the phone… (automatic - keeps trying)"
                else -> "off (automatic on this device type)"
            },
            color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold
        )
        Text(
            "Fully automatic: on the phone, the direct broadcast starts with " +
                "the built-in server; on the TV, FlameTV searches by itself, joins " +
                "the phone, points at ${FlameServer.DIRECT_BASE} and syncs - and " +
                "reconnects by itself if the link drops. No router and no " +
                "repeater app needed - and while direct-connected, the TV's " +
                "internet (TMDB, updates, posters) rides through the phone's " +
                "built-in proxy on this same link. If it ever fails to come " +
                "up, use Reconnect below.",
            color = TextSecondary, fontSize = 14.sp, lineHeight = 20.sp
        )
        if (direct.message.isNotBlank()) {
            Text(direct.message, color = Color(0xFF8BC34A), fontSize = 14.sp, lineHeight = 20.sp)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            if (!hasDirectPerm) {
                Button(
                    onClick = { directPermLauncher.launch(DirectLink.requiredPermission()) },
                    colors = ButtonDefaults.buttonColors(containerColor = FlameRed, contentColor = Color.White),
                    modifier = Modifier.height(50.dp)
                        .tvActivate { directPermLauncher.launch(DirectLink.requiredPermission()) }
                ) { Text("Allow nearby devices (direct link)", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
            }
            Button(
                onClick = {
                    if (!hasDirectPerm) directPermLauncher.launch(DirectLink.requiredPermission())
                    else viewModel.reconnectDirectLink()
                },
                colors = ButtonDefaults.buttonColors(containerColor = FlameRed, contentColor = Color.White),
                modifier = Modifier.height(50.dp)
                    .tvActivate {
                        if (!hasDirectPerm) directPermLauncher.launch(DirectLink.requiredPermission())
                        else viewModel.reconnectDirectLink()
                    }
            ) { Text("Reconnect direct link", fontSize = 16.sp, fontWeight = FontWeight.Bold) }

            // Phone-only: force the TV to check for updates right now
            if (!isTelevision && direct.isGroupOwner) {
                Button(
                    onClick = { viewModel.forceUpdateTv() },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A2A32), contentColor = Color.White),
                    modifier = Modifier.height(50.dp)
                        .tvActivate { viewModel.forceUpdateTv() }
                ) { Text("Force TV update now", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
            }

            Button(
                onClick = {
                    if (isTelevision) viewModel.disconnectDirectLink()
                    else viewModel.stopDirectBroadcast()
                },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A2A32), contentColor = Color.White),
                modifier = Modifier.height(50.dp)
                    .tvActivate {
                        if (isTelevision) viewModel.disconnectDirectLink()
                        else viewModel.stopDirectBroadcast()
                    }
            ) {
                Text(
                    if (isTelevision) "Disconnect direct link" else "Stop direct broadcast",
                    fontSize = 16.sp, fontWeight = FontWeight.Bold
                )
            }
        }
        Button(
            onClick = onOpenInternet,
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A2A32), contentColor = Color.White),
            modifier = Modifier.height(50.dp)
                .tvActivate { onOpenInternet() }
        ) { Text("Internet & proxy logs", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
        // Peer connection disabled - direct link forms automatically
        if (direct.groupFormed) {
            Text(
                "Direct link active - TV connected to phone",
                color = Color(0xFF8BC34A), fontSize = 14.sp, fontWeight = FontWeight.SemiBold
            )
        }

        if (hasFileAccess) {
            Text(
                "File access: granted ✓ (built-in server can read the FlameTV folder)",
                color = Color(0xFF8BC34A), fontSize = 14.sp
            )
        } else {
            Text(
                "File access: needed once so the built-in server can read " +
                    "/storage/emulated/0/FlameTV (Android security prompt, one time only).",
                color = TextSecondary, fontSize = 14.sp, lineHeight = 20.sp
            )
            Button(
                onClick = {
                    try {
                        context.startActivity(
                            Intent(
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:" + context.packageName)
                            )
                        )
                    } catch (e: Exception) {
                        // Settings screen unavailable on this device.
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A2A32), contentColor = Color.White),
                modifier = Modifier.height(50.dp)
            ) { Text("Grant file access", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
        }

        // Manual sync (automatic sync also runs on launch + every minute) --
        Button(
            onClick = { viewModel.syncVirtualFolder(effective()) },
            enabled = !syncing,
            colors = ButtonDefaults.buttonColors(containerColor = FlameRed, contentColor = Color.White),
            modifier = Modifier.height(50.dp)
                .tvActivate { if (!syncing) viewModel.syncVirtualFolder(effective()) }
        ) {
            Text(if (syncing) "Syncing…" else "Sync library now", fontSize = 16.sp, fontWeight = FontWeight.Bold)
        }

        // App updates (automatic from GitHub Releases) ----------------------
        Button(
            onClick = { viewModel.checkForUpdates(force = true) },
            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A2A32), contentColor = Color.White),
            modifier = Modifier.height(50.dp)
                .tvActivate { viewModel.checkForUpdates(force = true) }
        ) { Text("Check for app updates", fontSize = 16.sp, fontWeight = FontWeight.Bold) }

        Text(
            "Installed version: $appVersion. New versions are checked automatically " +
                "on launch, downloaded in the background, and only ask for one tap " +
                "on the system Install button (Android requires that confirmation " +
                "for every app). " + updateStatus.ifBlank { "Install once - updates arrive by themselves." },
            color = TextSecondary, fontSize = 13.sp, lineHeight = 20.sp
        )

        // Downloads / automation role ---------------------------------------
        Text(
            "Downloads (phone automation)",
            color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.Bold
        )
        Box(
            Modifier.fillMaxWidth()
                .background(Color(0xFF0E0E12), androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
                .padding(18.dp)
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isTelevision) {
                    Text(
                        "Blocked on this TV",
                        color = FlameRed, fontSize = 16.sp, fontWeight = FontWeight.Bold
                    )
                    Text(
                        DeviceRole.automationBlockedReason() + " Use Discover on the " +
                            "phone to queue titles; the phone downloads them into the " +
                            "virtual folder and this TV sees them on the next sync.",
                        color = TextSecondary, fontSize = 14.sp, lineHeight = 20.sp
                    )
                } else {
                    Text(
                        "Phone automation active · $queuedRequests request(s) queued",
                        color = Color(0xFF8BC34A), fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        "Discover on this phone queues TMDB titles in a hidden " +
                            "queue inside the virtual folder. The Termux helper " +
                            "(server-tools/download_requests.py) matches them against " +
                            "RSS feeds you configure, or uses a magnet/torrent link you " +
                            "paste, and Transmission downloads straight into " +
                            "/storage/emulated/0/FlameTV.",
                        color = TextSecondary, fontSize = 13.sp, lineHeight = 19.sp
                    )
                    Text(
                        "Storage: downloads land directly in the virtual folder and " +
                            "finished files are moved with an atomic rename, so no " +
                            "second copy is ever needed. To keep internal storage " +
                            "completely free, set FLAMETV_MEDIA_DIR to an SD-card or " +
                            "network mount before starting the helper.",
                        color = TextSecondary, fontSize = 13.sp, lineHeight = 19.sp
                    )
                    Text(
                        "One-time Termux setup: pkg install transmission, then run " +
                            "~/server-tools/start_download_requests.sh (it only talks " +
                            "to Transmission on 127.0.0.1 - never exposed to the internet).",
                        color = TextSecondary, fontSize = 13.sp, lineHeight = 19.sp
                    )
                }
            }
        }

        // Artwork (optional) -------------------------------------------------
        ServerField(
            label = "TMDB API Key (prefilled from the build - override only if yours differs)",
            value = tmdbKey,
            onChange = {
                tmdbKey = it
                // Save immediately: the choice persists across screens,
                // app restarts and in-app updates.
                viewModel.saveTmdbKey(it)
            },
            placeholder = "Paste key for posters and episode art"
        )

        // Auto-skip opening credits/recaps on TV episodes
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(
                checked = saved.autoSkipOpening,
                onCheckedChange = { viewModel.setAutoSkipOpening(it) }
            )
            Text(
                "Auto-skip opening credits/recaps",
                color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 12.dp)
            )
        }

        // Advanced: manual server URL ---------------------------------------
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = showAdvanced, onCheckedChange = { showAdvanced = it })
            Text(
                "Advanced: use a custom server URL instead of auto-discovery",
                color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 12.dp)
            )
        }
        if (showAdvanced) {
            ServerField(
                label = "Server URL",
                value = serverUrl,
                onChange = { serverUrl = it },
                placeholder = "http://192.168.1.20:8000"
            )
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.fillMaxWidth()) {
                ServerField(
                    label = "Username (optional)", value = username,
                    onChange = { username = it }, placeholder = "Optional", modifier = Modifier.weight(1f)
                )
                ServerField(
                    label = "Password (optional)", value = password,
                    onChange = { password = it }, placeholder = "Optional", password = true,
                    modifier = Modifier.weight(1f)
                )
            }
            Button(
                onClick = { viewModel.saveSettings(effective()) },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A2A32), contentColor = Color.White),
                modifier = Modifier.height(50.dp)
                    .tvActivate { viewModel.saveSettings(effective()) }
            ) { Text("Save custom server", fontSize = 16.sp, fontWeight = FontWeight.Bold) }
        }
        // Open server in VLC app
        if (serverUrl.isNotBlank()) {
            Button(
                onClick = { ExternalPlayerDetector.openInBestInstalledPlayer(context, serverUrl) },
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2A2A32), contentColor = Color.White),
                modifier = Modifier.height(40.dp).align(Alignment.End)
            ) { Text("Open in VLC", fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
        }

        Text(
            "How it stays automatic:\n" +
                "• Every FlameTV install is prewired to the one server " +
                "(${FlameServer.LAN_BASE} on Wi-Fi, ${FlameServer.DIRECT_BASE} over the direct link) " +
                "and discovers/re-syncs it on launch automatically.\n" +
                "• On the hosting phone, the auto-sync watcher (Termux) moves each " +
                "finished torrent download into /storage/emulated/0/FlameTV and " +
                "removes duplicates from Download.\n" +
                "• Apps re-sync their library on launch and every minute, so new " +
                "videos appear without opening this screen.",
            color = TextSecondary, fontSize = 13.sp, lineHeight = 20.sp,
            modifier = Modifier.padding(top = 10.dp)
        )
    }
}

private fun isBuiltInServerRunning(context: Context): Boolean {
    return try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        @Suppress("DEPRECATION")
        am.getRunningServices(Int.MAX_VALUE).any {
            it.service.className == MediaServerService::class.java.name
        }
    } catch (e: Exception) {
        false
    }
}

@Composable
private fun ServerField(
    label: String,
    value: String,
    onChange: (String) -> Unit,
    placeholder: String,
    password: Boolean = false,
    modifier: Modifier = Modifier
) {
    Column(modifier) {
        Text(label, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(bottom = 6.dp))
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            placeholder = { Text(placeholder, color = TextSecondary) },
            singleLine = true,
            visualTransformation = if (password) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                focusedBorderColor = Color.White, unfocusedBorderColor = Color(0xFF555555),
                focusedContainerColor = Color(0xFF1C1C22), unfocusedContainerColor = Color(0xFF1C1C22),
                cursorColor = Color.White
            ),
            modifier = Modifier.fillMaxWidth()
        )
    }
}
