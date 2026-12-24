package com.flametv.server

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** A discovered server: base URL plus credentials from its mDNS TXT token, if any. */
data class DiscoveredServer(
    val url: String,
    val username: String = "",
    val password: String = ""
)

/**
 * Finds a FlameTV media server on the local Wi-Fi via mDNS (_flametv._tcp.),
 * as advertised by MediaServerService running on another device (e.g. the
 * phone hosting the library). Blocks up to [timeoutMs]; call from a
 * background dispatcher. Returns the server (URL like http://192.168.1.20:8000
 * - the host from the mDNS record, rewritten to the canonical prewired port
 * (see FlameServer) - and, when the host uses its auto-token, the credentials
 * to stream from it) or null when nothing answered in time.
 */
object ServiceDiscovery {

    fun discover(context: Context, timeoutMs: Long = 6000): DiscoveredServer? {
        val manager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager ?: return null
        val latch = CountDownLatch(1)
        val resultRef = AtomicReference<DiscoveredServer?>(null)
        // This device's own advertisements (its embedded server, seen via
        // loopback/LAN) are kept only as a fallback: a LAN library host
        // (e.g. a Debian box serving the full folder) must win over the
        // phone's own small Termux folder when both advertise.
        val fallbackRef = AtomicReference<DiscoveredServer?>(null)
        val ownHosts = MediaServerService.ownIpv4Hosts()
        // Android drops multicast without the lock on many devices; LAN
        // library hosts (e.g. a Debian box) are otherwise never seen.
        val multicastLock = runCatching {
            (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                ?.createMulticastLock("flametv-mdns")
                ?.apply { setReferenceCounted(false); acquire() }
        }.getOrNull()

        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {
                // Another service may still resolve; the timeout decides.
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                try {
                    @Suppress("DEPRECATION")
                    val host = serviceInfo.host?.hostAddress
                    if (!host.isNullOrBlank() && serviceInfo.port > 0) {
                        val h = if (host.contains(':')) "[$host]" else host
                        // Auto-token from the TXT record (absent when the
                        // host set an explicit password on purpose).
                        @Suppress("DEPRECATION")
                        val attrs = serviceInfo.attributes
                        val token = attrs?.entries
                            ?.firstOrNull { it.key.equals(ServerAuth.TXT_TOKEN_KEY, ignoreCase = true) }
                            ?.let { String(it.value, Charsets.UTF_8) }
                            .orEmpty()
                        val discovered = DiscoveredServer(
                            // Canonical prewired port (FlameServer:8000)
                            // on the discovered host - never the :8100
                            // embedded fallback another device advertises.
                            url = FlameServer.normalize("http://$h:${serviceInfo.port}"),
                            username = if (token.isNotBlank()) ServerAuth.TOKEN_USER else "",
                            password = token
                        )
                        if (host in ownHosts) {
                            // Own advertisement: remember as fallback, but
                            // keep waiting for a LAN library host.
                            fallbackRef.compareAndSet(null, discovered)
                            return
                        }
                        resultRef.set(discovered)
                    }
                } catch (e: Exception) {
                    // resolved with unusable address; treat as not found
                }
                latch.countDown()
            }
        }

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {
                latch.countDown()
            }

            override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String?) {}
            override fun onDiscoveryStopped(serviceType: String?) {}
            override fun onServiceLost(serviceInfo: NsdServiceInfo?) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                try {
                    @Suppress("DEPRECATION")
                    manager.resolveService(serviceInfo, resolveListener)
                } catch (e: Exception) {
                    latch.countDown()
                }
            }
        }

        try {
            manager.discoverServices(
                MediaServerService.SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                discoveryListener
            )
        } catch (e: Exception) {
            runCatching { multicastLock?.release() }
            return null
        }
        try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            // fall through with whatever we have
        }
        try {
            manager.stopServiceDiscovery(discoveryListener)
        } catch (e: Exception) {
            // ignore
        }
        runCatching { multicastLock?.release() }
        return resultRef.get() ?: fallbackRef.get()
    }
}
