package com.flametv.server

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.flametv.automation.DeviceRole
import java.io.File
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface

/**
 * Foreground service hosting the built-in media server. Serves the canonical
 * library folder (/storage/emulated/0/FlameTV) on [PORT] and advertises it via
 * mDNS (_flametv._tcp.) so FlameTV on TVs/other devices discovers it with zero
 * setup. Only advertises when the folder actually contains videos, so a TV
 * running the same APK never advertises its own empty folder.
 *
 * Note on ports: cross-device clients always use the phone's unified Termux
 * server on the canonical port (see FlameServer, :8000 - library incl.
 * incomplete titles, updates, Play Now). This embedded server stays on
 * :8100 because on the phone the Termux server already owns 8000; it is the
 * same-device loopback fallback and the first-install /download bootstrap.
 * Clients rewrite any cross-device :8100 URL to :8000 (FlameServer.normalize).
 */
class MediaServerService : Service() {

    private var server: EmbeddedHttpServer? = null
    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val channelId = "flametv_media_server"
        val nm = getSystemService(NotificationManager::class.java)
        nm?.createNotificationChannel(
            NotificationChannel(channelId, "FlameTV media server", NotificationManager.IMPORTANCE_LOW)
        )
        val notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("FlameTV media server")
            .setContentText("Serving this device's FlameTV folder on your Wi-Fi")
            .setSmallIcon(android.R.drawable.ic_menu_upload)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(1, notification)
        }

        val root = pickRoot()
        server = EmbeddedHttpServer(
            root, PORT, pickBindAddresses(),
            credentialsProvider = { ServerAuth.credentials(applicationContext) }
        ).also { it.start() }
        instance = this
        if (hasVideos(root)) {
            advertise()
        }
        // Direct link (phone side): hosting means broadcasting, so a TV can
        // reach this server over Wi-Fi Direct with no router at all. The
        // group-owner transition rebinds the server onto 192.168.49.1 via
        // rebind() (DirectLink calls it). TVs never broadcast - they are
        // the receivers.
        if (!DeviceRole.isTelevision(applicationContext) &&
            DirectLink.hasPermission(applicationContext)
        ) {
            try {
                DirectLink.superviseHost(applicationContext)
            } catch (e: Exception) {
                // no permission / no Wi-Fi Direct: LAN serving still works
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    /** Restarts the embedded server onto a freshly picked bind-address set
     *  (see companion [rebind]). */
    @Synchronized
    private fun rebindNow() {
        val fresh = EmbeddedHttpServer(
            pickRoot(), PORT, pickBindAddresses(),
            credentialsProvider = { ServerAuth.credentials(applicationContext) }
        )
        val old = server
        server = fresh
        old?.stop()
        fresh.start()
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        server?.stop()
        server = null
        // Stopping the host server also stops the direct broadcast; a
        // restart (e.g. saveSettings) recreates it from onCreate.
        if (!DeviceRole.isTelevision(applicationContext)) {
            try {
                DirectLink.stopBroadcast(applicationContext)
            } catch (e: Exception) {
                // already down
            }
        }
        try {
            registrationListener?.let { nsdManager?.unregisterService(it) }
        } catch (e: Exception) {
            // already unregistered
        }
        registrationListener = null
        super.onDestroy()
    }

    private fun advertise() {
        try {
            val manager = getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return
            nsdManager = manager
            val info = NsdServiceInfo().apply {
                serviceName = SERVICE_NAME
                serviceType = SERVICE_TYPE
                port = PORT
                // Zero-setup pairing: FlameTV clients on this Wi-Fi read
                // the auto-token from TXT and use it as their server
                // password automatically. Never advertised when the user
                // set an explicit password (then no secret leaves the
                // device and clients must enter it manually).
                if (ServerAuth.usesAutoToken(applicationContext)) {
                    setAttribute(ServerAuth.TXT_TOKEN_KEY, ServerAuth.autoToken(applicationContext))
                }
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onRegistrationFailed(info: NsdServiceInfo?, errorCode: Int) {}
                override fun onUnregistrationFailed(info: NsdServiceInfo?, errorCode: Int) {}
                override fun onServiceRegistered(info: NsdServiceInfo?) {}
                override fun onServiceUnregistered(info: NsdServiceInfo?) {}
            }
            registrationListener = listener
            manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            // mDNS is a convenience; the server still works by direct URL.
        }
    }

    companion object {
        const val PORT = 8100
        const val SERVICE_TYPE = "_flametv._tcp."
        const val SERVICE_NAME = "FlameTV"

        @Volatile
        private var instance: MediaServerService? = null

        /**
         * Rebinds the running built-in server onto the CURRENT interface
         * set. Called by DirectLink when the phone becomes (or stops
         * being) the Wi-Fi Direct group owner, so the server gains (or
         * drops) the 192.168.49.1 p2p address picked up by
         * [pickBindAddresses]. No-op when this device is not hosting.
         */
        fun rebind(context: Context) {
            val svc = instance ?: return
            try {
                svc.rebindNow()
            } catch (e: Exception) {
                // keep the old binding; LAN serving is unaffected
            }
        }

        /**
         * Addresses to bind: loopback (this device's own installs) plus
         * EVERY private (RFC1918, site-local) IPv4 address on any up
         * interface - home Wi-Fi (wlan) and the Wi-Fi Direct group-owner
         * interface (p2p, typically 192.168.49.1) alike. That is what
         * lets a TV download FlameTV.apk over a SiFi session with no
         * home Wi-Fi at all. Never 0.0.0.0 and never a public/mobile
         * address - only trusted local radio links, never the internet.
         */
        fun pickBindAddresses(): List<InetAddress> {
            val result = mutableListOf(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("::1"))
            try {
                for (iface in NetworkInterface.getNetworkInterfaces().toList()) {
                    if (iface.isLoopback) continue
                    for (addr in iface.inetAddresses.toList()) {
                        if (addr is Inet4Address && addr.isSiteLocalAddress) {
                            result.add(addr)
                        }
                    }
                }
            } catch (e: Exception) {
                // loopback only
            }
            return result.distinct()
        }

        /** This device's own IPv4 host addresses (loopback + site-local,
         *  incl. the Wi-Fi Direct 192.168.49.1 when hosting). Used to tell
         *  "my own server" apart from a LAN library host during sync. */
        fun ownIpv4Hosts(): Set<String> {
            val result = mutableSetOf("127.0.0.1", "localhost")
            try {
                for (iface in NetworkInterface.getNetworkInterfaces().toList()) {
                    if (iface.isLoopback) continue
                    for (addr in iface.inetAddresses.toList()) {
                        if (addr is Inet4Address && addr.isSiteLocalAddress) {
                            addr.hostAddress?.let(result::add)
                        }
                    }
                }
            } catch (e: Exception) {
                // loopback only
            }
            return result
        }

        /** Site-local IPv4 addresses on this device as probe URLs
         *  (http://<ip>:<port>). Lets clients try the actual bound LAN
         *  addresses directly instead of only hardcoded IPs. */
        fun pickProbeBases(port: Int = PORT): List<String> {
            val result = mutableListOf<String>()
            try {
                for (iface in NetworkInterface.getNetworkInterfaces().toList()) {
                    if (iface.isLoopback) continue
                    for (addr in iface.inetAddresses.toList()) {
                        if (addr is Inet4Address && addr.isSiteLocalAddress) {
                            result.add("http://${addr.hostAddress}:$port")
                        }
                    }
                }
            } catch (e: Exception) {
                // ignore
            }
            return result.distinct()
        }

        fun pickRoot(): File {
            val flame = File("/storage/emulated/0/FlameTV")
            if (flame.isDirectory) return flame
            val download = File("/storage/emulated/0/Download")
            if (download.isDirectory) return download
            flame.mkdirs()
            return flame
        }

        fun hasVideos(root: File): Boolean {
            return try {
                root.walkTopDown().maxDepth(3).any { f ->
                    f.isFile && com.flametv.data.parser.TorrentFilenameParser.isVideoFile(f.name)
                }
            } catch (e: Exception) {
                false
            }
        }

        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, MediaServerService::class.java)
                )
            } catch (e: Exception) {
                // Android 12+ may reject background FGS starts; launching the
                // app always works, boot-start is best-effort.
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, MediaServerService::class.java))
            } catch (e: Exception) {
                // nothing to stop
            }
        }
    }
}
