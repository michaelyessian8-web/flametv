package com.flametv.server

import android.content.Context
import android.net.wifi.WifiManager
import java.net.InetAddress
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The ONE FlameTV server address, prewired into every build.
 *
 * Library sync, app updates (APK + version manifest), Play-now streaming,
 * transcoding and the /download page all come from the same server: the
 * phone's Termux server on port [PORT]. Only the host changes with the
 * link in use:
 *  - Wi-Fi Direct (no router): http://192.168.49.1:8000 (phone is group owner)
 *  - Phone hotspot / OEM direct variant: http://172.29.243.225:8000
 *    (the phone's address on that link; the server binds it dynamically
 *    whenever the hotspot interface carries it)
 *  - Home LAN: http://192.168.254.211:8000 (the phone's usual LAN address)
 *  - Debian LAN library host: http://192.168.12.209:8000 (hotspot: http://192.168.50.1:8000) (full folder +
 *    TorrServer-backed Play Now; probed on LAN sync so the phone does not
 *    fall back to indexing its own small Termux folder)
 *  - This device itself: http://127.0.0.1:8000
 *
 * Devices never need anything typed in: the direct link applies the direct
 * address automatically, LAN sync probes [prewiredBases], and update
 * checks try the same bases (IP-based, no DNS/internet needed).
 *
 * Legacy compatibility: builds before the unification saved/discovered
 * the built-in embedded server at port 8100 (finished files only - no
 * incomplete titles, no Play Now, no transcode). [normalize] rewrites any
 * non-loopback :8100 URL to :8000 on the same host, so an old saved URL
 * or mDNS discovery result self-heals to the full server instead of
 * silently syncing a partial library. Loopback :8100 is left alone: it
 * is this device's own embedded fallback/bootstrap server, never a
 * cross-device target. (The embedded server keeps port 8100 internally
 * because on the phone the Termux server already owns 8000; clients
 * simply never point at 8100 on another device.)
 */
object FlameServer {

    /** Canonical port for every cross-device FlameTV service. */
    const val PORT = 8000

    /** Phone's Wi-Fi Direct group-owner address (no router needed). */
    const val DIRECT_HOST = "192.168.49.1"

    /** HTTP proxy port on the phone: the SAME [PORT] as the library
     *  server itself. The phone server answers absolute-URI requests
     *  and CONNECT tunnels (same-/24 clients only), so a TV joined to
     *  the direct group - which has no gateway - routes its internet
     *  hosts through the phone at 192.168.49.1:8000 (see AppNet).
     *  Phone-hosted traffic (192.168.49.1:8000 origin-form paths)
     *  always bypasses the proxy and goes direct. Legacy builds used
     *  a SOCKS5 proxy on :1080; that bind is retired in favour of the
     *  one prewired port. */
    const val DIRECT_PROXY_PORT = PORT

    /** Phone's usual home-LAN address. */
    const val LAN_HOST = "192.168.254.211"

    /** Phone's address on its hotspot / OEM direct-variant link
     *  (172.29.x.x). The Termux server binds this dynamically while the
     *  hotspot interface carries it (media_binds_watcher), so a TV that
     *  joined that link reaches the full server here with no discovery. */
    const val HOTSPOT_HOST = "172.29.243.225"

    /** Debian LAN library host (full folder + TorrServer Play Now) -
     *  fallback when the live gateway can't be read. The live value is
     *  resolved by [libraryHost] so a host Wi-Fi/IP change (new upstream
     *  SSID, router reboot, etc.) self-heals instead of leaving saved
     *  stream URLs pointing at a dead address. */
    const val LIBRARY_HOST_FALLBACK = "192.168.12.209"
    const val DEBIAN_HOTSPOT_HOST = "192.168.50.1"

    const val DIRECT_BASE = "http://$DIRECT_HOST:$PORT"
    const val HOTSPOT_BASE = "http://$HOTSPOT_HOST:$PORT"
    const val LAN_BASE = "http://$LAN_HOST:$PORT"
    const val DEBIAN_HOTSPOT_BASE = "http://$DEBIAN_HOTSPOT_HOST:$PORT"
    const val LOOPBACK_BASE = "http://127.0.0.1:$PORT"

    /** Debian library host resolved from the current default gateway
     *  (the AP/router the TV is joined to), falling back to
     *  [LIBRARY_HOST_FALLBACK]. Re-resolved at most once per minute. */
    fun libraryHost(context: Context): String {
        val now = System.currentTimeMillis()
        if (_libraryHost != null && now - _libraryHostResolvedAt < 60_000L) {
            return _libraryHost!!
        }
        val gateway = try {
            val wm = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val dhcp = wm?.dhcpInfo
            if (dhcp != null && dhcp.gateway != 0) {
                // dhcp.gateway is an int in network byte order; format it as
                // a dotted-quad IP without depending on android.text.Formatter.
                val bytes = intToBytes(dhcp.gateway)
                InetAddress.getByAddress(bytes).hostAddress
            } else null
        } catch (e: Exception) {
            null
        }
        _libraryHost = gateway ?: LIBRARY_HOST_FALLBACK
        _libraryHostResolvedAt = now
        return _libraryHost!!
    }

    @Volatile private var _libraryHost: String? = null
    @Volatile private var _libraryHostResolvedAt = 0L

    /** Converts an int in network byte order to a 4-byte array for InetAddress. */
    private fun intToBytes(value: Int): ByteArray =
        byteArrayOf(
            (value shr 24 and 0xff).toByte(),
            (value shr 16 and 0xff).toByte(),
            (value shr 8 and 0xff).toByte(),
            (value and 0xff).toByte()
        )

    /** http://<gateway>:8000 for the Debian library host on the current link. */
    fun libraryBase(context: Context): String = "http://${libraryHost(context)}:$PORT"

    /** Prewired server bases, tried in order whenever no saved server
     *  answers (setup, update checks, downloads). Points straight at the
     *  Debian library host: its hotspot AP first (devices joined to it),
     *  then its dynamic LAN address, then the phone's Wi-Fi Direct link
     *  as a last resort. Probes fail fast when a base is down. */
    fun prewiredBases(context: Context): List<String> =
        listOf(DEBIAN_HOTSPOT_BASE, libraryBase(context), DIRECT_BASE)

    /** http://<host>:8000 for a bare host/IP (IPv6 bracketed). */
    fun baseForHost(host: String): String {
        val h = host.trim().trim('[', ']')
        val shown = if (h.contains(':')) "[$h]" else h
        return "http://$shown:$PORT"
    }

    private fun isLoopbackHost(host: String): Boolean {
        val h = host.trim().trim('[', ']').lowercase()
        return h == "localhost" || h == "::1" || h.startsWith("127.")
    }

    /** True when the host is a private/RFC1918 site-local address (LAN). */
    private fun isSiteLocalHost(host: String): Boolean {
        val h = host.trim().trim('[', ']').lowercase()
        return h.startsWith("192.168.") || h.startsWith("172.16.") || h.startsWith("172.17.") ||
               h.startsWith("172.18.") || h.startsWith("172.19.") || h.startsWith("172.20.") ||
               h.startsWith("172.21.") || h.startsWith("172.22.") || h.startsWith("172.23.") ||
               h.startsWith("172.24.") || h.startsWith("172.25.") || h.startsWith("172.26.") ||
               h.startsWith("172.27.") || h.startsWith("172.28.") || h.startsWith("172.29.") ||
               h.startsWith("172.30.") || h.startsWith("172.31.") || h == "10.0.0.0" ||
               h == "10.255.255.255"
    }

    /**
     * Canonical form of a server base URL: trimmed, no trailing slash, and
     * a legacy cross-device :8100 port rewritten to :8000 (same host) only
     * for public/mobile hosts. Site-local/LAN addresses keep the original port
     * so the embedded server at :8100 is reachable from TV on the same LAN.
     * Blank/invalid URLs are returned trimmed but otherwise unchanged so
     * the existing validation/error paths still report them.
     */
    fun normalize(url: String): String {
        val trimmed = url.trim()
        if (trimmed.isBlank()) return trimmed
        val parsed = trimmed.toHttpUrlOrNull() ?: return trimmed.trimEnd('/')
        // Only rewrite :8100 → :8000 for non-private hosts (public/mobile).
        // Site-local addresses (LAN) keep :8100 so the embedded server can
        // serve TV streaming directly over the LAN without Termux involvement.
        return if (parsed.port == MediaServerService.PORT && !isLoopbackHost(parsed.host) && !isSiteLocalHost(parsed.host)) {
            parsed.newBuilder().port(PORT).build().toString().trimEnd('/')
        } else {
            trimmed.trimEnd('/')
        }
    }
}
