package com.flametv.server

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat
import com.flametv.automation.DeviceRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets

/** Live state of the Wi-Fi Direct (peer-to-peer) link, for the UI. */
data class DirectState(
    val p2pEnabled: Boolean = true,
    val broadcasting: Boolean = false,
    val groupFormed: Boolean = false,
    val isGroupOwner: Boolean = false,
    /** Group-owner (phone) address once a group exists, e.g. 192.168.49.1. */
    val ownerAddress: String? = null,
    val peers: List<WifiP2pDevice> = emptyList(),
    val searching: Boolean = false,
    val message: String = ""
)

/**
 * Wi-Fi Direct link between the phone (broadcast / group owner) and a TV
 * (receiver / client) - no router, no internet and no third-party
 * repeater app needed. The phone becomes group owner (typically
 * 192.168.49.1); the TV then uses the phone's unified server (FlameServer)
 * at http://192.168.49.1:8000 - the same IP:port for library, updates and
 * streaming as on the home LAN - while the built-in server rebinds onto
 * the p2p interface (MediaServerService.rebind) as a fallback.
 *
 * On the TV client the app also binds its sockets to the p2p network
 * and routes internet hosts through the phone's HTTP proxy (:8000)
 * (see AppNet), so sync/playback work even when a dead Ethernet would
 * otherwise win the default-network race, and TMDB/updates/posters
 * load with no router at all.
 *
 * Automated by default (see [autoStart]): the phone starts broadcasting
 * whenever its built-in server runs, and a TV keeps searching and
 * auto-connects to the phone as soon as it appears (and again after any
 * drop). [reconnect] is the manual "Reconnect direct link" button used
 * when automation did not pick the link up.
 *
 * Process-lifetime singleton: the receiver is registered once on the
 * application context and never removed, so a broadcast started in
 * Server Setup keeps running after navigating away.
 */
object DirectLink {

    /** Broadcast network name shown on the TV. The platform requires
     *  ^DIRECT-xy.* so "DIRECT-FlameTV" is the closest valid spelling of
     *  "direct flametv". A passphrase is mandatory alongside a name in
     *  WifiP2pConfig.Builder; P2P clients joining via FlameTV don't need
     *  it, but a legacy Wi-Fi join (TV settings menu) does. */
    const val GROUP_NAME = "DIRECT-FlameTV"
    const val GROUP_PASSPHRASE = "flametv-direct"

    private val _state = MutableStateFlow(DirectState())
    val state: StateFlow<DirectState> = _state.asStateFlow()

    @Volatile private var manager: WifiP2pManager? = null
    @Volatile private var channel: WifiP2pManager.Channel? = null
    @Volatile private var appContext: Context? = null

    /** TV-side automation: keep searching and auto-connect to the phone. */
    @Volatile private var autoReceiver = false
    @Volatile private var connecting = false
    @Volatile private var broadcastStarting = false
    @Volatile private var lastConnectAttemptAt = 0L
    private var discoveryJob: Job? = null

    /** Phone-side supervision (see [superviseHost]): while true, the
     *  host loop keeps the broadcast group alive. */
    @Volatile private var autoHost = false
    private var hostJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private fun lastPeerAddress(): String? = try {
        appContext?.getSharedPreferences("flametv_direct", Context.MODE_PRIVATE)
            ?.getString("last_peer", null)
    } catch (e: Exception) {
        null
    }

    private fun saveLastPeer(address: String?) {
        if (address.isNullOrBlank()) return
        try {
            appContext?.getSharedPreferences("flametv_direct", Context.MODE_PRIVATE)
                ?.edit()?.putString("last_peer", address)?.apply()
        } catch (e: Exception) {
            // remembering the peer is best-effort only
        }
    }

    /** The peer automation should prefer: the last phone we joined, else
     *  the first available FlameTV peer. Unknown devices (roku, phones,
     *  etc.) are never auto-connected to and never trigger a connect prompt. */
    private fun isFlamePeer(device: WifiP2pDevice): Boolean {
        val name = device.deviceName?.lowercase() ?: return false
        return name.contains("flametv") || name.contains("direct-flametv") ||
            name.startsWith("direct-")
    }

    private fun preferredPeer(peers: List<WifiP2pDevice>): WifiP2pDevice? {
        val flamePeers = peers.filter { isFlamePeer(it) }
        val last = lastPeerAddress()
        if (!last.isNullOrBlank()) {
            flamePeers.firstOrNull { it.deviceAddress.equals(last, ignoreCase = true) }
                ?.let { return it }
        }
        return flamePeers.firstOrNull { it.status == WifiP2pDevice.AVAILABLE }
            ?: flamePeers.firstOrNull()
    }

    /** API 33+ needs NEARBY_WIFI_DEVICES; older Android needs location. */
    fun requiredPermission(): String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
        else Manifest.permission.ACCESS_FINE_LOCATION

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, requiredPermission()) ==
            PackageManager.PERMISSION_GRANTED

    @Synchronized
    fun ensureInit(context: Context) {
        if (manager != null) return
        val app = context.applicationContext
        appContext = app
        val mgr = app.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager ?: run {
            _state.update { it.copy(message = "Wi-Fi Direct is not supported on this device.") }
            return
        }
        manager = mgr
        channel = mgr.initialize(app, Looper.getMainLooper()) {
            // Channel lost (e.g. Wi-Fi toggled): next ensureInit re-creates.
            manager = null
            channel = null
        }
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                when (intent.action) {
                    WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                        val enabled = intent.getIntExtra(
                            WifiP2pManager.EXTRA_WIFI_STATE, -1
                        ) == WifiP2pManager.WIFI_P2P_STATE_ENABLED
                        _state.update {
                            it.copy(
                                p2pEnabled = enabled,
                                message = if (enabled) it.message
                                else "Wi-Fi is off - turn Wi-Fi on to use Direct link."
                            )
                        }
                        if (enabled) refreshConnection()
                    }
                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                        val m = manager
                        val ch = channel
                        if (m != null && ch != null) {
                            m.requestPeers(ch) { peers ->
                                _state.update {
                                    it.copy(peers = peers.deviceList.toList(), searching = false)
                                }
                                maybeAutoConnect()
                            }
                        }
                    }
                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION,
                    WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> refreshConnection()
                }
            }
        }
        // Protected system broadcasts (only the system can send these),
        // so EXPORTED is safe and satisfies targetSdk 34 requirements.
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        refreshConnection()
    }

    private fun refreshConnection() {
        val m = manager ?: return
        val ch = channel ?: return
        val app = appContext ?: return
        m.requestConnectionInfo(ch) { info ->
            val wasOwner = _state.value.isGroupOwner
            val formed = info?.groupFormed == true
            val owner = formed && info?.isGroupOwner == true
            if (formed) {
                connecting = false
                broadcastStarting = false
            }
            _state.update {
                it.copy(
                    groupFormed = formed,
                    isGroupOwner = owner,
                    ownerAddress = if (formed) info?.groupOwnerAddress?.hostAddress else null,
                    broadcasting = when {
                        formed && owner -> true
                        !formed -> false
                        else -> it.broadcasting
                    },
                    message = when {
                        formed && owner -> "Direct broadcast ON ($GROUP_NAME) - the TV can connect now."
                        formed -> "Connected direct to the phone."
                        it.broadcasting -> "Direct broadcast starting - waiting for the group…"
                        else -> it.message
                    }
                )
            }
            // Group-owner transitions change the interface set: rebind the
            // built-in server so it listens on (or drops) 192.168.49.1.
            if (owner && !wasOwner) MediaServerService.rebind(app)
            if (!formed && wasOwner) MediaServerService.rebind(app)
            // TV client: bind sockets to the p2p network (AppNet) so the
            // direct link is actually used for sync/playback/proxy.
            AppNet.syncBinding(app)
        }
    }

    /** Phone: become group owner so a TV can join and stream from us. */
    fun startBroadcast(context: Context) = startBroadcastAttempt(context, 0)

    private fun startBroadcastAttempt(context: Context, attempt: Int) {
        ensureInit(context)
        val m = manager
        val ch = channel
        if (m == null || ch == null) {
            _state.update { it.copy(message = "Wi-Fi Direct is not available on this device.") }
            return
        }
        if (!hasPermission(context)) {
            _state.update { it.copy(message = "Allow the nearby-devices permission first (button above).") }
            return
        }
        val now = _state.value
        if (now.isGroupOwner) {
            _state.update { it.copy(message = "Direct broadcast already ON at ${FlameServer.baseForHost(now.ownerAddress ?: FlameServer.DIRECT_HOST)}.") }
            return
        }
        // Service start and app launch both call this; a second createGroup
        // while the first is still landing returns BUSY and would clear the
        // broadcasting flag, so dedupe in-flight attempts.
        if (broadcastStarting) return
        if (now.broadcasting && now.groupFormed) return
        broadcastStarting = true
        autoReceiver = false
        _state.update { it.copy(broadcasting = true, message = "Starting direct broadcast…") }
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                broadcastStarting = false
                _state.update { it.copy(message = "Direct broadcast starting - waiting for the group…") }
                refreshConnection()
            }
            override fun onFailure(reason: Int) {
                broadcastStarting = false
                _state.update {
                    it.copy(broadcasting = false, message = failureText("start broadcast", reason))
                }
                // BUSY usually means a teardown from a just-stopped service
                // instance is still landing: retry a couple of times.
                if (reason == WifiP2pManager.BUSY && attempt < 2) {
                    val app = appContext ?: context.applicationContext
                    scope.launch {
                        delay(1_500)
                        if (!_state.value.isGroupOwner) startBroadcastAttempt(app, attempt + 1)
                    }
                }
            }
        }
        // Named broadcast so the TV sees "DIRECT-FlameTV" in its Wi-Fi
        // list. WifiP2pConfig.Builder needs API 29+ and a passphrase
        // alongside the name; older devices get a plain unnamed group.
        val config = try {
            WifiP2pConfig.Builder()
                .setNetworkName(GROUP_NAME)
                .setPassphrase(GROUP_PASSPHRASE)
                .build()
        } catch (t: Throwable) {
            null
        }
        if (config != null) m.createGroup(ch, config, listener) else m.createGroup(ch, listener)
    }

    /** Phone: tear the group down. */
    fun stopBroadcast(context: Context) {
        ensureInit(context)
        autoHost = false
        val m = manager
        val ch = channel
        if (m == null || ch == null) return
        m.removeGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                _state.update {
                    it.copy(broadcasting = false, groupFormed = false, isGroupOwner = false, ownerAddress = null, message = "Direct broadcast stopped.")
                }
                refreshConnection()
            }
            override fun onFailure(reason: Int) {
                _state.update { it.copy(message = failureText("stop broadcast", reason)) }
            }
        })
    }

    /** TV: look for the phone's broadcast group. Peers arrive via receiver. */
    fun discover(context: Context) {
        ensureInit(context)
        val m = manager
        val ch = channel
        if (m == null || ch == null) {
            _state.update { it.copy(message = "Wi-Fi Direct is not available on this device.") }
            return
        }
        if (!hasPermission(context)) {
            _state.update { it.copy(message = "Allow the nearby-devices permission first (button above).") }
            return
        }
        if (_state.value.groupFormed) {
            _state.update { it.copy(searching = false, message = "Already connected direct.") }
            return
        }
        _state.update { it.copy(searching = true, message = "Searching for the phone…") }
        m.discoverPeers(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { /* peers arrive via the receiver */ }
            override fun onFailure(reason: Int) {
                _state.update {
                    it.copy(searching = false, message = failureText("search", reason))
                }
            }
        })
    }

    /** TV: connect to the selected phone peer as a client. */
    fun connectTo(context: Context, device: WifiP2pDevice) = connectAttempt(context, device, 0)

    private fun connectAttempt(context: Context, device: WifiP2pDevice, attempt: Int) {
        ensureInit(context)
        val m = manager
        val ch = channel
        if (m == null || ch == null) return
        if (_state.value.groupFormed || _state.value.isGroupOwner) return
        connecting = true
        lastConnectAttemptAt = System.currentTimeMillis()
        saveLastPeer(device.deviceAddress)
        val label = try {
            device.deviceName?.takeIf { it.isNotBlank() } ?: device.deviceAddress
        } catch (e: Exception) {
            device.deviceAddress
        }
        // Attempt 0: plain device-address join (no credential). Attempt 1
        // (only after a refusal): join by the known group name+password,
        // for groups created with WifiP2pConfig.Builder (DIRECT-FlameTV).
        val config: WifiP2pConfig? = if (attempt == 0) {
            WifiP2pConfig().apply {
                deviceAddress = device.deviceAddress
                wps.setup = 0 // WpsInfo.DISABLED (constant not in this SDK)
                groupOwnerIntent = 0 // prefer to stay the client
            }
        } else {
            try {
                WifiP2pConfig.Builder()
                    .setDeviceAddress(android.net.MacAddress.fromString(device.deviceAddress.uppercase()))
                    .setNetworkName(GROUP_NAME)
                    .setPassphrase(GROUP_PASSPHRASE)
                    .build()
            } catch (t: Throwable) {
                null
            }
        }
        if (config == null) {
            connecting = false
            return
        }
        _state.update { it.copy(message = "Connecting to $label…") }
        m.connect(ch, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() { refreshConnection() }
            override fun onFailure(reason: Int) {
                if (attempt == 0 && !_state.value.groupFormed) {
                    connectAttempt(context, device, 1)
                } else {
                    connecting = false
                    _state.update { it.copy(message = failureText("connect", reason)) }
                }
            }
        })
    }

    /** TV automation: as soon as a peer appears, join the phone. Throttled
     *  so a refused attempt retries on the next discovery cycle, not in a
     *  hot loop. */
    private fun maybeAutoConnect() {
        if (!autoReceiver) return
        val st = _state.value
        if (st.groupFormed || st.isGroupOwner) return
        val sinceAttempt = System.currentTimeMillis() - lastConnectAttemptAt
        // A fresh attempt is in flight: wait. A stale one (no group ever
        // formed) expires so the next discovery cycle retries.
        if (connecting && sinceAttempt < 30_000L) return
        if (sinceAttempt < 20_000L) return
        val app = appContext ?: return
        val target = preferredPeer(st.peers) ?: return
        if (!isFlamePeer(target)) return
        connectTo(app, target)
    }

    /** TV automation loop: search again and again until the direct link is
     *  up, and again after it drops, until the user disconnects manually. */
    @Synchronized
    private fun startReceiverLoop(context: Context) {
        if (discoveryJob?.isActive == true) return
        val app = context.applicationContext
        discoveryJob = scope.launch {
            while (isActive && autoReceiver) {
                val st = _state.value
                if (!st.groupFormed && !st.isGroupOwner && hasPermission(app)) {
                    discover(app)
                }
                delay(15_000)
            }
        }
    }

    /** TV: turn automation on (search + auto-connect) without connecting
     *  to anything immediately beyond starting the search. */
    fun enableAutoReceiver(context: Context) {
        ensureInit(context)
        autoReceiver = true
        if (!hasPermission(context)) {
            _state.update {
                it.copy(message = "Allow the nearby-devices permission so the TV can find the phone by itself.")
            }
            return
        }
        startReceiverLoop(context)
    }

    /**
     * Phone-side supervision, paired with the TV receiver loop: while
     * the built-in server hosts, keep the broadcast group alive. Groups
     * vanish on their own (firmware idle removal, Wi-Fi toggles, a
     * createGroup that never lands) and nothing used to recreate them
     * until the app was reopened - so a TV searching for a dead group
     * could never reconnect. Polls every 20s; a group stuck in
     * "broadcasting but never formed" for over 45s is torn down and
     * recreated.
     */
    fun superviseHost(context: Context) {
        ensureInit(context)
        if (!hasPermission(context)) return
        autoHost = true
        startHostLoop(context.applicationContext)
    }

    @Synchronized
    private fun startHostLoop(app: Context) {
        if (hostJob?.isActive == true) return
        hostJob = scope.launch {
            var stuckSince = 0L
            while (isActive && autoHost) {
                val st = _state.value
                when {
                    st.isGroupOwner -> stuckSince = 0L
                    broadcastStarting || !hasPermission(app) -> Unit
                    st.broadcasting -> {
                        val now = System.currentTimeMillis()
                        if (stuckSince == 0L) stuckSince = now
                        if (now - stuckSince > 45_000L) {
                            stuckSince = 0L
                            recreateBroadcast(app)
                        }
                    }
                    else -> {
                        stuckSince = 0L
                        startBroadcast(app)
                    }
                }
                delay(20_000)
            }
        }
    }

    /** Tear down a half-formed group and broadcast again (either
     *  outcome of removeGroup proceeds to a fresh createGroup). */
    private fun recreateBroadcast(app: Context) {
        val m = manager
        val ch = channel
        if (m != null && ch != null) {
            m.removeGroup(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() { startBroadcast(app) }
                override fun onFailure(reason: Int) { startBroadcast(app) }
            })
        } else {
            startBroadcast(app)
        }
    }

    /**
     * Automatic setup, called when the app opens:
     *  - TV (receiver): keep searching for the phone and auto-connect.
     *  - Phone (host): start the direct broadcast (only while its built-in
     *    media server is enabled, so Stop server also stops broadcasting
     *    when the service is torn down).
     * Safe to call repeatedly; both branches are idempotent.
     */
    fun autoStart(context: Context, hostEnabled: Boolean) {
        ensureInit(context)
        if (!hasPermission(context)) {
            _state.update {
                it.copy(message = "Direct link needs the nearby-devices permission once - see Server Setup.")
            }
            return
        }
        if (DeviceRole.isTelevision(context)) {
            enableAutoReceiver(context)
        } else if (hostEnabled) {
            superviseHost(context)
        } else {
            autoHost = false
        }
    }

    /**
     * Manual "Reconnect direct link" button:
     *  - phone already broadcasting -> just rebind the server and report
     *  - phone not broadcasting -> (re)create the group
     *  - TV already connected -> report (the ViewModel re-applies the
     *    direct server URL and re-syncs)
     *  - TV not connected -> connect to a known peer now, else search
     *    (automation stays on afterwards)
     */
    fun reconnect(context: Context) {
        ensureInit(context)
        val app = context.applicationContext
        if (!hasPermission(context)) {
            _state.update { it.copy(message = "Allow the nearby-devices permission first (button above).") }
            return
        }
        val st = _state.value
        when {
            st.isGroupOwner -> {
                MediaServerService.rebind(app)
                _state.update {
                    it.copy(message = "Direct broadcast ON at ${FlameServer.baseForHost(st.ownerAddress ?: FlameServer.DIRECT_HOST)} - the TV can connect now.")
                }
                refreshConnection()
            }
            st.groupFormed -> {
                _state.update { it.copy(message = "Connected direct to the phone at ${st.ownerAddress ?: ""}.") }
                refreshConnection()
            }
            DeviceRole.isTelevision(context) -> {
                autoReceiver = true
                startReceiverLoop(context)
                connecting = false
                lastConnectAttemptAt = 0L
                refreshConnection()
                val target = preferredPeer(_state.value.peers)
                if (target != null) {
                    connectTo(context, target)
                } else {
                    discover(context)
                }
            }
            else -> {
                // Phone: tear down any half-formed group, then broadcast again.
                val m = manager
                val ch = channel
                if (m != null && ch != null && (st.broadcasting || st.groupFormed)) {
                    m.removeGroup(ch, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() { startBroadcast(context) }
                        override fun onFailure(reason: Int) {
                            connecting = false
                            startBroadcast(context)
                        }
                    })
                } else {
                    startBroadcast(context)
                }
            }
        }
    }

    /** TV: leave the group and stop auto-reconnecting (the Reconnect
     *  button or a fresh app open turns automation back on). */
    fun disconnect(context: Context) {
        ensureInit(context)
        autoReceiver = false
        connecting = false
        discoveryJob?.cancel()
        discoveryJob = null
        val m = manager
        val ch = channel
        if (m == null || ch == null) return
        m.removeGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                _state.update {
                    it.copy(groupFormed = false, isGroupOwner = false, ownerAddress = null, message = "Disconnected direct link.")
                }
                refreshConnection()
            }
            override fun onFailure(reason: Int) {
                _state.update { it.copy(message = failureText("disconnect", reason)) }
            }
        })
    }

    private fun failureText(what: String, reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct is not supported on this device."
        WifiP2pManager.BUSY -> "Wi-Fi Direct is busy - wait a moment and try again."
        WifiP2pManager.ERROR -> "Couldn't $what (Wi-Fi Direct error). Make sure Wi-Fi is on" +
            if (Build.VERSION.SDK_INT < 33) " and Location services are turned on" else "" +
            ", then try again."
        else -> "Couldn't $what (error $reason). Try again."
    }

    /** UDP broadcast port used for the "Force TV Update" signal. */
    const val UDP_PORT = 18888
    /** UDP broadcast message: "UPDATE_CHECK" sent over the p2p network. */
    const val UPDATE_CHECK_MSG = "FLAMETV_FORCE_UPDATE"

    /** Phone: send a UDP broadcast to force the TV to check for updates. */
    fun forceUpdate(context: Context) {
        ensureInit(context)
        val app = appContext ?: context.applicationContext
        if (!hasPermission(context)) {
            _state.update { it.copy(message = "Allow the nearby-devices permission first.") }
            return
        }
        val st = _state.value
        // Only the group owner (phone) sends the broadcast; the TV listens.
        if (!st.isGroupOwner) {
            _state.update { it.copy(message = "Only the phone (group owner) can send the force-update signal.") }
            return
        }
        // Broadcast to all devices on the Wi-Fi Direct network
        try {
            val socket = DatagramSocket()
            val broadcastAddr = InetAddress.getByName("255.255.255.255")
            val sendAddr = InetSocketAddress(broadcastAddr, UDP_PORT)
            val msg = UPDATE_CHECK_MSG.toByteArray(StandardCharsets.UTF_8)
            socket.send(DatagramPacket(msg, msg.size, sendAddr))
            socket.close()
            _state.update { it.copy(message = "Force-update signal sent to TV") }
        } catch (e: Exception) {
            _state.update { it.copy(message = "Force-update failed: ${e.message}") }
        }
    }

    /** Phone: send a cast command (play on TV) or remote control (ctl) over UDP. */
    fun sendCast(context: Context, payload: String) {
        ensureInit(context)
        val app = appContext ?: context.applicationContext
        if (!hasPermission(context)) {
            _state.update { it.copy(message = "Allow the nearby-devices permission first.") }
            return
        }
        val st = _state.value
        if (!st.isGroupOwner) {
            _state.update { it.copy(message = "Only the phone (group owner) can cast.") }
            return
        }
        try {
            val socket = DatagramSocket()
            val broadcastAddr = InetAddress.getByName("255.255.255.255")
            val sendAddr = InetSocketAddress(broadcastAddr, UDP_PORT)
            val msg = payload.toByteArray(StandardCharsets.UTF_8)
            socket.send(DatagramPacket(msg, msg.size, sendAddr))
            socket.close()
        } catch (e: Exception) {
            _state.update { it.copy(message = "Cast failed: ${e.message}") }
        }
    }

}
