package com.flametv

import android.app.Activity
import android.content.res.Configuration
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.flametv.data.database.MediaItemEntity
import com.flametv.automation.DeviceRole
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.screen.DiscoverScreen
import com.flametv.ui.screen.RemoteScreen
import com.flametv.player.RemoteBridge
import com.flametv.ui.screen.DetailsScreen
import com.flametv.ui.screen.HomeScreen
import com.flametv.ui.screen.LibraryScreen
import com.flametv.ui.screen.CloudShowScreen
import com.flametv.data.network.TorBoxClient
import com.flametv.ui.screen.PlayerScreen
import com.flametv.ui.screen.SearchScreen
import com.flametv.ui.screen.AddTorrentScreen
import com.flametv.ui.settings.AISettingsScreen
import com.flametv.ui.settings.TorBoxAuthScreen
import com.flametv.ui.screen.TorBoxScreen
// removed: ServerSetupScreen (auto-discovery only, no manual server setup UI)

import com.flametv.ui.theme.BackgroundBlack
import com.flametv.ui.theme.FlameRed
import com.flametv.ui.theme.FlameTVTheme
import com.flametv.ui.theme.SurfaceDark
import com.flametv.server.DirectLink
import com.flametv.server.MediaServerService
import com.flametv.update.UpdateChecker
import com.flametv.ui.theme.TextSecondary
import com.flametv.ui.tvClickable
import kotlinx.coroutines.delay
import org.json.JSONObject

class MainActivity : ComponentActivity() {

    /** Activity-level ViewModel so media-key handling works from any screen. */
    private val viewModel: com.flametv.ui.LibraryViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            FlameTVTheme {
                FlameTvApp()
            }
        }
    }

    /**
     * Global Bluetooth HID media-key handling.
     * Routes play/pause, skip, stop, fast-forward and rewind from a paired
     * Bluetooth TV remote to the active player via [LibraryViewModel.sendRemoteCtl].
     * Outside the player screen these are harmless no-ops (nothing observes the
     * flow), so a press on the home/library screens won't do anything unexpected.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
                KeyEvent.KEYCODE_MEDIA_PLAY,
                KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                    viewModel.sendRemoteCtl("pause") // toggles play/pause in PlayerScreen
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                    viewModel.sendRemoteCtl("forward")
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_REWIND -> {
                    viewModel.sendRemoteCtl("rewind")
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_STOP -> {
                    viewModel.sendRemoteCtl("stop")
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_NEXT -> {
                    viewModel.sendRemoteCtl("pause") // next/skip handled by next-source fallback
                    return true
                }
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                    viewModel.sendRemoteCtl("rewind")
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }
}

private data class RailDestination(val route: String, val label: String, val glyph: String)

/**
 * Discover is available on TV too: "Play now" streams through the phone host,
 * so the TV stores nothing. Queueing permanent downloads stays phone-only.
 */
private fun railDestinationsFor(isTelevision: Boolean, torboxAuthorized: Boolean = false): List<RailDestination> = buildList {
    add(RailDestination("search", "Search", "⌕"))
    add(RailDestination("home", "Home", "⌂"))
    // Streaming service catalogue (Most Popular, Trending, per-provider, Stream)
    add(RailDestination("discover", "Discover", "✦"))
    // Unified library: all library + discovery titles merged
    add(RailDestination("library", "My Library", "▦"))
    // Movies: library movies + discovery movie titles
    add(RailDestination("movies", "Movies", "🎬"))
    // TV Shows: library shows + discovery show titles
    add(RailDestination("tv", "TV Shows", "📺"))
    // Manual Sync button on TV: rediscover host + re-sync library
    add(RailDestination("sync", "Sync Library", "⟳"))
    // Magnet/torrent adder moved off Discover into its own phone-only tab
    if (!isTelevision) add(RailDestination("addtorrent", "Add Torrent", "◆"))
    // Phone-only TV remote: controls the TV over the FlameServer :8000 link
    if (!isTelevision) add(RailDestination("remote", "TV Remote", "📱"))
    if (!torboxAuthorized) add(RailDestination("torbox-auth", "TorBox Auth", "🔑"))
    // AI & Playback Optimization settings (phone and TV)
    add(RailDestination("settings", "Settings", "⚙"))
}

@Composable
private fun FlameTvApp() {
    val navController = rememberNavController()
    val viewModel: LibraryViewModel = viewModel()
    LaunchedEffect(Unit) { viewModel.fetchTorboxKeyFromHost() }
    LaunchedEffect(Unit) { viewModel.watchLibrary(autoRefresh = true) }
    val backStack by navController.currentBackStackEntryAsState()
    val currentRoute = (backStack?.destination?.route ?: "home").substringBefore("?")
    val isPlayer = currentRoute.startsWith("player") || currentRoute.startsWith("stream")
    val isDetails = currentRoute.startsWith("details")

    val latestRelease by viewModel.latestRelease.collectAsState()
    val updateProgress by viewModel.updateProgress.collectAsState()
    val updateStatus by viewModel.updateStatus.collectAsState()
    val updateNeedsReinstall by viewModel.updateNeedsReinstall.collectAsState()
    var dismissedUpdateTag by remember { mutableStateOf<String?>(null) }

    // Cast: the phone sends a "cast" command over the direct link (UDP);
    // the TV starts playing the cast URL. "ctl" ops drive the active
    // session (handled inside PlayerScreen). One-way only: the TV
    // shows its own position on-screen.
    val castCmd by viewModel.castCommand.collectAsState()
    LaunchedEffect(castCmd) {
        val cmd = castCmd ?: return@LaunchedEffect
        try {
            val json = JSONObject(cmd)
            if (json.optString("cmd") == "cast") {
                val url = json.optString("url")
                if (url.isNotBlank()) {
                    val title = json.optString("title", "Cast")
                    val pos = json.optLong("pos", 0L)
                    navController.navigate(
                        "cast-player/${java.net.URLEncoder.encode(url, "UTF-8")}" +
                            "?title=${java.net.URLEncoder.encode(title, "UTF-8")}&pos=$pos"
                    ) { launchSingleTop = true }
                }
            }
        } catch (e: Exception) {
            // malformed cast - ignore
        }
    }

    // Start this device's built-in media server (best-effort on TVs, where it
    // serves an empty folder and does not advertise) and run zero-setup
    // auto-discovery + index sync so a fresh install works immediately.
    val serverContext = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var resumeTick by remember { mutableStateOf(0) }
    var canInstall by remember { mutableStateOf(UpdateChecker.canInstall(serverContext)) }
    LaunchedEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTick++
                canInstall = UpdateChecker.canInstall(serverContext)
                viewModel.checkForUpdates(force = true)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
    }

    LaunchedEffect(Unit) {
        // Respect a Stop chosen in Server Setup (persisted across restarts).
        val hostEnabled = viewModel.hostServerEnabled()
        if (hostEnabled) MediaServerService.start(serverContext)
        // Direct link (Wi-Fi Direct, no router/internet): a TV auto-searches
        // for the phone and joins it; a hosting phone auto-broadcasts. The
        // manual Reconnect button lives in Server Setup.
        DirectLink.autoStart(serverContext, hostEnabled)
        viewModel.autoSetupAndSync()
        viewModel.refreshAIStatus()
        // Library auto-refresh: newly finished downloads appear within a
        // minute without reopening the app or visiting Server Setup.
        while (true) {
            kotlinx.coroutines.delay(60_000)
            viewModel.autoSetupAndSync()
        }
    }

    fun openDetails(item: MediaItemEntity) {
        navController.navigate("details/${item.id}") { launchSingleTop = true }
    }
    fun play(item: MediaItemEntity, startFromBeginning: Boolean = false) {
        // Queued/downloading placeholders have a synthetic download:// URL
        // that no player can open. Stream them from the host instead.
        if (item.incomplete || item.url.startsWith("download://")) {
            viewModel.streamLibraryTitle(item)
            navController.navigate("stream") { launchSingleTop = true }
            return
        }
        navController.navigate("player/${item.id}?restart=$startFromBeginning") {
            launchSingleTop = true
        }
    }
    fun playCloud(tb: TorBoxClient.TorBoxItem) {
        val key = viewModel.settings.value.torboxApiKey.ifBlank { com.flametv.BuildConfig.TORBOX_API_KEY }
        val file = TorBoxClient.bestPlaybackFile(tb.files)
        val url = if (file != null) {
            TorBoxClient.playbackUrl(key, tb.id, file.id)
        } else {
            TorBoxClient.playbackUrlZip(key, tb.id)
        }
        val epTag = Regex("""S\d{1,2}E\d{1,2}""", RegexOption.IGNORE_CASE).find(tb.name)?.value
        val cloudTitle = tb.displayTitle.ifBlank { tb.name }
        viewModel.setTorboxPlayback(MediaItemEntity(
            url = url,
            fileName = file?.name ?: tb.name,
            title = if (epTag != null) "$cloudTitle · $epTag" else cloudTitle
        ))
        navController.navigate("player/0") { launchSingleTop = true }
    }

    /** TorBox next-episode: replace the current player route (fresh position). */
    fun playTorboxNext(tb: TorBoxClient.TorBoxItem) {
        val key = viewModel.settings.value.torboxApiKey.ifBlank { com.flametv.BuildConfig.TORBOX_API_KEY }
        val file = TorBoxClient.bestPlaybackFile(tb.files)
        val url = if (file != null) {
            TorBoxClient.playbackUrl(key, tb.id, file.id)
        } else {
            TorBoxClient.playbackUrlZip(key, tb.id)
        }
        val epTag = Regex("""S\d{1,2}E\d{1,2}""", RegexOption.IGNORE_CASE).find(tb.name)?.value
        val cloudTitle = tb.displayTitle.ifBlank { tb.name }
        viewModel.setTorboxPlayback(MediaItemEntity(
            url = url,
            fileName = file?.name ?: tb.name,
            title = if (epTag != null) "$cloudTitle · $epTag" else cloudTitle
        ))
        navController.navigate("player/0") {
            launchSingleTop = true
            popUpTo("player/{itemId}?restart={restart}") { inclusive = true }
        }
    }

    fun openCloudShow(title: String) {
        val encoded = java.net.URLEncoder.encode(title, "UTF-8").replace("+", "%20")
        navController.navigate("cloudshow?title=$encoded") {
            launchSingleTop = true
        }
    }

    // Adaptive chrome: side rail on TV / large / landscape windows, bottom bar on
    // compact phone windows. Recomposes automatically when a phone rotates
    // (orientation is unrestricted in the manifest; configChanges are handled).
    val configuration = LocalConfiguration.current
    val isTv = (configuration.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION
    val largeScreen = isTv || configuration.screenWidthDp >= 600
    val appContext = LocalContext.current
    val settings by viewModel.settings.collectAsState()
    val torboxAuthorized = settings.torboxApiKey.isNotBlank() || com.flametv.BuildConfig.TORBOX_API_KEY.isNotBlank()
    // TV remote bridge: polls the FlameServer host for remote-control
    // commands pushed from the phone app. TV-only; starts once the
    // server URL is known so the phone can control this TV over the
    // FlameServer :8000 link (hotspot, LAN, or Wi-Fi Direct).
    val activity = LocalContext.current as? Activity
    val remoteBridge = remember(appContext, settings.serverUrl, activity) {
        RemoteBridge(
            context = appContext,
            activity = activity,
            viewModel = viewModel,
            serverBase = settings.serverUrl.trimEnd('/').let { if (it.isEmpty()) "" else it }
        )
    }
    LaunchedEffect(settings.serverUrl, isTv) {
        remoteBridge.stop()
        if (isTv && settings.serverUrl.isNotBlank()) {
            remoteBridge.start()
        }
    }
    LaunchedEffect(settings.torboxApiKey) { viewModel.loadTorboxItems() }
    val torboxItems by viewModel.torboxItems.collectAsState()
    val torboxPlaybackItem by viewModel.torboxPlaybackItem.collectAsState()
    val isTelevision = remember(appContext) { DeviceRole.isTelevision(appContext) }
    val destinations = remember(isTelevision, torboxAuthorized) { railDestinationsFor(isTelevision, torboxAuthorized) }
    val onSelectDest: (String) -> Unit = { dest ->
        navController.navigate(dest) {
            popUpTo("home") { saveState = true }
            launchSingleTop = true
            restoreState = true
        }
    }

    Column(Modifier.fillMaxSize().background(BackgroundBlack)) {
        Row(Modifier.weight(1f).fillMaxWidth()) {
            if (!isPlayer && largeScreen) {
                NavigationRail(
                    currentRoute = currentRoute,
                    destinations = destinations,
                    onSelect = onSelectDest
                )
            }
            NavHost(
            navController = navController,
            startDestination = "home",
            modifier = Modifier.weight(1f).fillMaxSize()
        ) {
            composable("home") {
                HomeScreen(
                    viewModel = viewModel,
                    onOpenDetails = ::openDetails,
                    onPlay = { play(it) },
                    onOpenCatalog = { item, mediaType ->
                        navController.navigate(
                            "discover?tmdbId=${item.id}&mediaType=$mediaType"
                        ) { launchSingleTop = true }
                    },
                    onOpenDiscover = { onSelectDest("discover") }
                )
            }
            composable("discover") {
                DiscoverScreen(
                    viewModel = viewModel,
                    onOpenStream = { navController.navigate("stream") },
                    onPlayLibrary = { play(it) },
                    onOpenLibraryDetails = ::openDetails
                )
            }
            composable(
                route = "discover?tmdbId={tmdbId}&mediaType={mediaType}",
                arguments = listOf(
                    navArgument("tmdbId") { type = NavType.IntType; defaultValue = -1 },
                    navArgument("mediaType") { type = NavType.StringType; defaultValue = "" }
                )
            ) { entry ->
                val tmdbId = entry.arguments?.getInt("tmdbId") ?: -1
                val mediaType = entry.arguments?.getString("mediaType").orEmpty()
                DiscoverScreen(
                    viewModel = viewModel,
                    onOpenStream = { navController.navigate("stream") },
                    onPlayLibrary = { play(it) },
                    onOpenLibraryDetails = ::openDetails,
                    initialSelection = if (tmdbId > 0 && mediaType.isNotBlank()) {
                        tmdbId to mediaType
                    } else null
                )
            }
            composable("search") {
                SearchScreen(viewModel = viewModel, onOpenDetails = ::openDetails)
            }
            composable("library") {
                val allItems by viewModel.allItems.collectAsState()
                LaunchedEffect(Unit) { viewModel.loadTorboxItems() }
                LibraryScreen("Library", allItems, isShows = false, torboxItems = torboxItems, onOpenDetails = ::openDetails, onPlayCloud = { tb -> playCloud(tb) },
                    onOpenCloudShow = { show -> openCloudShow(show) })
            }
            composable("movies") {
                val allItems by viewModel.allItems.collectAsState()
                LaunchedEffect(Unit) { viewModel.loadTorboxItems() }
                LibraryScreen("Movies", allItems.filter { !it.isTv }, isShows = false, torboxItems = torboxItems, onOpenDetails = ::openDetails, onPlayCloud = { tb -> playCloud(tb) },
                    onOpenCloudShow = { show -> openCloudShow(show) })
            }
            composable("tv") {
                val allItems by viewModel.allItems.collectAsState()
                LaunchedEffect(Unit) { viewModel.loadTorboxItems() }
                LibraryScreen("TV Shows", allItems.filter { it.isTv }, isShows = true, torboxItems = torboxItems, onOpenDetails = ::openDetails, onPlayCloud = { tb -> playCloud(tb) },
                    onOpenCloudShow = { show -> openCloudShow(show) })
            }
            composable("sync") {
                // Manual Sync trigger: rediscover the host and re-sync the
                // library. Shows progress so the TV user knows it's working.
                val syncStatus by viewModel.syncStatus.collectAsState()
                val isSyncing by viewModel.isSyncing.collectAsState()
                LaunchedEffect(Unit) { viewModel.autoSetupAndSync() }
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Syncing Library…", color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.Bold)
                        Text(
                            syncStatus.ifBlank { "Checking server…" },
                            color = TextSecondary, fontSize = 16.sp,
                            modifier = Modifier.padding(top = 12.dp)
                        )
                        if (isSyncing) {
                            LinearProgressIndicator(
                                modifier = Modifier.padding(top = 24.dp).fillMaxWidth(0.4f)
                            )
                        }
                    }
                }
            }
            composable("addtorrent") {
                // Magnet/torrent adder lives on its own phone-only tab,
                // keeping Discover a pure browse page.
                AddTorrentScreen(viewModel = viewModel)
            }
            composable("remote") {
                RemoteScreen(viewModel = viewModel)
            }
            composable("settings") {
                AISettingsScreen(
                    viewModel = viewModel,
                    onBack = { navController.popBackStack() }
                )
            }

            composable("torbox-auth") {
                TorBoxAuthScreen(
                    viewModel = viewModel,
                    onBack = { navController.popBackStack() }
                )
            }



            composable(
                route = "cloudshow?title={title}",
                arguments = listOf(navArgument("title") { type = NavType.StringType; defaultValue = "" })
            ) { entry ->
                val show = entry.arguments?.getString("title").orEmpty()
                val norm = show.replace(Regex("""\s+"""), " ").trim().lowercase()
                val eps = torboxItems.filter { tb ->
                    val label = tb.showTitle.ifBlank {
                        tb.displayTitle.replace(Regex("""\s*[-–]\s*S\d{1,2}E\d{1,2}.*$""", RegexOption.IGNORE_CASE), "")
                    }
                    val key = label.replace(Regex("""\s+"""), " ").trim().lowercase()
                    key == norm && Regex("""S\d{1,2}E\d{1,2}""", RegexOption.IGNORE_CASE)
                        .containsMatchIn(tb.displayTitle.ifBlank { tb.name } + " " + tb.name)
                }
                CloudShowScreen(
                    showTitle = show,
                    episodes = eps,
                    posterUrl = eps.firstOrNull()?.posterPath?.let { "https://image.tmdb.org/t/p/w500$it" } ?: "",
                    nowPlayingFileName = torboxPlaybackItem?.fileName.orEmpty(),
                    onPlayCloud = { tb -> playCloud(tb) },
                    onBack = { navController.popBackStack() }
                )
            }
            composable(
                route = "details/{itemId}",
                arguments = listOf(navArgument("itemId") { type = NavType.IntType })
            ) { entry ->
                val id = entry.arguments?.getInt("itemId") ?: 0
                DetailsScreen(viewModel = viewModel, startItemId = id, onPlay = { item, restart -> play(item, restart) }, onBack = { navController.popBackStack() })
            }
            composable(
                route = "player/{itemId}?restart={restart}",
                arguments = listOf(
                    navArgument("itemId") { type = NavType.IntType },
                    navArgument("restart") {
                        type = NavType.BoolType
                        defaultValue = false
                    }
                )
            ) { entry ->
                val id = entry.arguments?.getInt("itemId") ?: 0
                val restart = entry.arguments?.getBoolean("restart") ?: false
                PlayerScreen(
                    viewModel = viewModel,
                    itemId = id,
                    onExit = { navController.popBackStack() },
                    startFromBeginning = restart,
                    onPlayNext = { nextId ->
                        navController.navigate("player/$nextId") {
                            launchSingleTop = true
                            popUpTo("player/{itemId}?restart={restart}") { inclusive = true }
                        }
                    },
                    onPlayNextTorbox = { tb -> playTorboxNext(tb) }
                )
            }
            // "Play now": an ephemeral host-streamed torrent. Leaving this
            // route stops the stream and deletes the host's temporary copy.
            composable("stream") {
                val playback by viewModel.streamPlayback.collectAsState()
                val current = playback
                if (current == null) {
                    LaunchedEffect(Unit) {
                        if (navController.currentDestination?.route == "stream") {
                            navController.popBackStack()
                        }
                    }
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("Preparing stream…", color = Color.White)
                    }
                } else {
                    PlayerScreen(
                        viewModel = viewModel,
                        itemId = current.toMediaItem().id,
                        itemOverride = current.toMediaItem(),
                        onExit = {
                            viewModel.endStream()
                            navController.popBackStack()
                        },
                        onPlayNext = {}
                    )
                }
            }
            // Cast from phone: play a URL received over the direct link.
            // Route: cast-player/{encodedUrl}?title={title}&pos={posMs}
            composable(
                route = "cast-player/{encodedUrl}?title={title}&pos={pos}",
                arguments = listOf(
                    navArgument("encodedUrl") { type = NavType.StringType },
                    navArgument("title") { type = NavType.StringType },
                    navArgument("pos") { type = NavType.LongType }
                )
            ) { entry ->
                val url = java.net.URLDecoder.decode(
                    entry.arguments?.getString("encodedUrl") ?: "", "UTF-8"
                )
                val title = java.net.URLDecoder.decode(
                    entry.arguments?.getString("title") ?: "Cast", "UTF-8"
                )
                val pos = entry.arguments?.getLong("pos") ?: 0L
                val castItem = MediaItemEntity(
                    url = url,
                    fileName = title,
                    title = title,
                    isTv = false,
                    incomplete = false
                )
                PlayerScreen(
                    viewModel = viewModel,
                    itemId = 0,
                    itemOverride = castItem,
                    onExit = { navController.popBackStack() },
                    startFromBeginning = pos == 0L,
                    onPlayNext = {}
                )
            }
        }
    }
    if (!isPlayer && !largeScreen) {
        BottomNavBar(
            currentRoute = currentRoute,
            destinations = destinations,
            onSelect = onSelectDest
        )
    }

    // Automatic app update: downloaded in the background; only the final
    // system Install confirmation needs a tap. Releases discovered via
    // the phone's LAN/direct-link mirror download by themselves (no tap,
    // no internet) as soon as this screen is showing - never over the
    // player, and never when the user already tapped "Later".
    val lanRelease = latestRelease?.takeIf {
        it.fromLanMirror && !isPlayer && dismissedUpdateTag != it.tagName
    }
    LaunchedEffect(lanRelease?.tagName, isPlayer, canInstall) {
        val rel = lanRelease ?: return@LaunchedEffect
        if (updateProgress == null && canInstall) {
            viewModel.downloadAndInstallUpdate(rel)
        }
    }
    latestRelease
        ?.takeIf { !isPlayer && dismissedUpdateTag != it.tagName }
        ?.let { release ->
            AlertDialog(
                onDismissRequest = { dismissedUpdateTag = release.tagName },
                title = { Text("FlameTV ${release.tagName} is available") },
                text = {
                    Column {
                        Text(
                            if (release.fromLanMirror)
                                "A newer version is being downloaded over your local/direct link. " +
                                "Once it finishes, tap Install to confirm. Your library settings and watch progress are kept."
                            else
                                "A newer version was downloaded from the internet. Install it now? Your library settings and watch progress are kept."
                        )
                        updateProgress?.let { p ->
                            Spacer(Modifier.height(16.dp))
                            LinearProgressIndicator(progress = { p }, modifier = Modifier.fillMaxWidth())
                            Text("Downloading update… ${(p * 100).toInt()}%")
                        }
                        val statusText = updateStatus
                        if (statusText.isNotBlank()) {
                            Spacer(Modifier.height(12.dp))
                            Text(statusText)
                        }
                    }
                },
                confirmButton = {
                    if (updateNeedsReinstall) {
                        Button(onClick = { dismissedUpdateTag = release.tagName }) { Text("OK") }
                    } else {
                        Button(
                            onClick = { viewModel.downloadAndInstallUpdate(release) },
                            enabled = updateProgress == null && canInstall
                        ) { Text(if (updateProgress != null) "Updating…" else if (release.fromLanMirror) "Install now" else "Update now") }
                    }
                },
                dismissButton = {
                    if (!release.fromLanMirror && !updateNeedsReinstall) {
                        TextButton(onClick = { dismissedUpdateTag = release.tagName }) { Text("Later") }
                    }
                }
            )
        }
    }
}

@Composable
private fun NavigationRail(
    currentRoute: String,
    destinations: List<RailDestination>,
    onSelect: (String) -> Unit
) {
    // Adaptive density: a 1080p TV is often only ~540dp tall, and the roomy
    // rail (header + 7 items at ~83dp each ≈ 680dp) overflows it, cutting off
    // the last destinations. On short screens switch to a compact rail
    // (~470dp total) and allow scrolling as a safety net so every item stays
    // reachable (D-pad focus scrolls the column automatically).
    val compact = LocalConfiguration.current.screenHeightDp < 700
    Column(
        Modifier.width(if (compact) 96.dp else 104.dp).fillMaxSize()
            .background(Color(0xFF0E0E12))
            .verticalScroll(rememberScrollState())
            .padding(top = if (compact) 12.dp else 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Top
    ) {
        Text("FLAME", color = FlameRed, fontSize = if (compact) 15.sp else 17.sp, fontWeight = FontWeight.Bold)
        Text("TV", color = Color.White, fontSize = if (compact) 15.sp else 17.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(bottom = if (compact) 10.dp else 26.dp))
        destinations.forEach { dest ->
            RailItem(
                glyph = dest.glyph,
                label = dest.label,
                selected = currentRoute == dest.route || (dest.route == "tv" && currentRoute.startsWith("details")),
                onClick = { onSelect(dest.route) },
                compact = compact
            )
        }
    }
}

/** Phone portrait navigation: bottom bar (same destinations as the TV rail). */
@Composable
private fun BottomNavBar(
    currentRoute: String,
    destinations: List<RailDestination>,
    onSelect: (String) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().background(Color(0xFF0E0E12)).padding(vertical = 6.dp)
    ) {
        destinations.forEach { dest ->
            val selected = currentRoute == dest.route ||
                (dest.route == "tv" && currentRoute.startsWith("details"))
            Column(
                Modifier.weight(1f)
                    .clip(RoundedCornerShape(10.dp))
                    .background(if (selected) SurfaceDark else Color.Transparent)
                    .tvClickable { onSelect(dest.route) }
                    .padding(vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(dest.glyph, color = if (selected) Color.White else TextSecondary, fontSize = 20.sp)
                Text(
                    dest.label, color = if (selected) Color.White else TextSecondary,
                    fontSize = 10.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
private fun RailItem(glyph: String, label: String, selected: Boolean, onClick: () -> Unit, compact: Boolean = false) {
    var focused by remember { mutableStateOf(false) }
    Column(
        Modifier.padding(vertical = if (compact) 3.dp else 6.dp).width(if (compact) 86.dp else 92.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) SurfaceDark else if (focused) Color(0xFF1F1F21) else Color.Transparent)
            .border(4.dp, if (focused) Color.White else Color.Transparent, RoundedCornerShape(10.dp))
            .onFocusChanged { focused = it.isFocused }
            .tvClickable { onClick() }
            .padding(vertical = if (compact) 7.dp else 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(glyph, color = if (selected || focused) Color.White else TextSecondary, fontSize = if (compact) 20.sp else 24.sp)
        Text(
            label,
            color = if (selected || focused) Color.White else TextSecondary,
            fontSize = if (compact) 10.sp else 12.sp, fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            textAlign = TextAlign.Center,
            maxLines = 1,
            modifier = Modifier.fillMaxWidth().padding(top = if (compact) 2.dp else 4.dp, start = 4.dp, end = 4.dp)
        )
    }
}
