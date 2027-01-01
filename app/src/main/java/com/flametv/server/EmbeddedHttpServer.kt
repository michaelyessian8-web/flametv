package com.flametv.server

import android.util.Base64
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread

/**
 * Minimal HTTP file server built into FlameTV: directory listings in the same
 * relative-href format as `python3 -m http.server` (which VirtualFolderCrawler
 * already understands) plus single-Range file serving so Media3 can stream and
 * seek. Thread-per-connection; only ever serves files under [root].
 *
 * Hardening: binds only the given addresses (loopback + home-LAN, never
 * 0.0.0.0), caps concurrent connections and header size, serves GET/HEAD
 * only, requires HTTP Basic auth when [credentialsProvider] returns
 * credentials (constant-time compare), and canonicalises every path so
 * nothing outside [root] - including same-prefix siblings such as
 * "FlameTV-secret" next to a "FlameTV" root - is ever reachable.
 */
class EmbeddedHttpServer(
    private val root: File,
    private val port: Int,
    private val bindAddresses: List<InetAddress> = emptyList(),
    private val credentialsProvider: (() -> Pair<String, String>?)? = null
) {

    @Volatile
    private var running = false
    private var serverSockets: List<ServerSocket> = emptyList()
    private val permits = Semaphore(MAX_CONNECTIONS)

    fun start() {
        if (running) return
        running = true
        thread(name = "flametv-http") {
            try {
                // Bind to the LAN/Wi-Fi + loopback addresses only (never
                // 0.0.0.0): the library must not be reachable from outside
                // the home network. Empty list falls back to both loopback
                // addresses (IPv4 127.0.0.1 and IPv6 ::1).
                val addrs = if (bindAddresses.isEmpty()) {
                    listOf(InetAddress.getByName("127.0.0.1"), InetAddress.getByName("::1"))
                } else {
                    bindAddresses.distinct()
                }
                val sockets = mutableListOf<ServerSocket>()
                for (addr in addrs) {
                    try {
                        sockets += ServerSocket(port, 50, addr)
                    } catch (e: Exception) {
                        // one address failing must not kill all bindings
                    }
                }
                serverSockets = sockets
                for (ss in sockets) {
                    thread(name = "flametv-http-accept") {
                        while (running) {
                            try {
                                val client = ss.accept()
                                if (!permits.tryAcquire()) {
                                    try { client.close() } catch (e: Exception) { /* ignore */ }
                                    continue
                                }
                                thread { handle(client) }
                            } catch (e: Exception) {
                                if (!running) break
                                // transient accept error: keep serving
                            }
                        }
                    }
                }
            } catch (e: Exception) {
                running = false
            }
        }
    }

    fun stop() {
        running = false
        for (ss in serverSockets) {
            try {
                ss.close()
            } catch (e: Exception) {
                // already closed
            }
        }
        serverSockets = emptyList()
    }

    private fun handle(client: Socket) {
        try {
            client.use { c ->
                c.soTimeout = 20_000
                serve(c)
            }
        } catch (e: Exception) {
            // client went away mid-stream; not fatal
        } finally {
            permits.release()
        }
    }

    /** Reads one CRLF/LF-terminated line, refusing lines over [MAX_LINE]. */
    private fun readLineBounded(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) break
            if (b != '\r'.code) {
                buf.write(b)
                if (buf.size() > MAX_LINE_BYTES) return null
            }
        }
        return buf.toString("UTF-8")
    }

    private fun serve(client: Socket) {
        val input = client.getInputStream()
        val requestLine = readLineBounded(input) ?: return
        val parts = requestLine.split(" ")
        if (parts.size < 2) return
        val method = parts[0].uppercase()
        val rawPath = parts[1].substringBefore('?')
        var range: String? = null
        var authorization: String? = null
        var headerCount = 0
        while (true) {
            val line = readLineBounded(input) ?: break
            if (line.isEmpty()) break
            if (++headerCount > MAX_HEADERS) return
            when {
                line.startsWith("Range:", ignoreCase = true) ->
                    range = line.substringAfter(':').trim()
                line.startsWith("Authorization:", ignoreCase = true) ->
                    authorization = line.substringAfter(':').trim()
            }
        }

        val decoded = try {
            URLDecoder.decode(rawPath, "UTF-8")
        } catch (e: Exception) {
            rawPath
        }
        val rel = decoded.trimStart('/')
        val rootCanon = root.canonicalFile
        val target = File(rootCanon, rel).canonicalFile
        val out = BufferedOutputStream(client.getOutputStream())

        fun sendHead(code: Int, reason: String, contentType: String, length: Long, extra: Map<String, String> = emptyMap()) {
            val sb = StringBuilder()
            sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
            sb.append("Content-Type: ").append(contentType).append("\r\n")
            sb.append("Content-Length: ").append(length).append("\r\n")
            sb.append("Accept-Ranges: bytes\r\n")
            sb.append("Connection: close\r\n")
            for ((k, v) in extra) {
                sb.append(k).append(": ").append(v).append("\r\n")
            }
            sb.append("\r\n")
            out.write(sb.toString().toByteArray(Charsets.UTF_8))
        }

        fun sendText(code: Int, reason: String, body: String, extra: Map<String, String> = emptyMap()) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            sendHead(code, reason, "text/plain; charset=utf-8", bytes.size.toLong(), extra)
            if (method != "HEAD") out.write(bytes)
            out.flush()
        }

        // TV download page: no auth (the APK is the same public file as on
        // GitHub Releases); videos below stay password-protected.
        if ((rel == "download" || rel == "download/") && (method == "GET" || method == "HEAD")) {
            sendDownloadPage(out, method)
            return
        }

        // Authentication first, before revealing anything about paths:
        // unauthenticated clients get 401 whether or not the file exists.
        // Exception: FlameTV.apk itself (public installer, so a TV browser
        // can download it without a password prompt).
        val expected = credentialsProvider?.invoke()
        val isApkFile = target.isFile && target.name.equals("FlameTV.apk", ignoreCase = true)
        if (expected != null && !isApkFile && !isAuthorized(authorization, expected.first, expected.second)) {
            sendText(
                401, "Unauthorized", "Unauthorized",
                mapOf("WWW-Authenticate" to "Basic realm=\"FlameTV library\"")
            )
            return
        }
        if (method != "GET" && method != "HEAD") {
            sendText(405, "Method Not Allowed", "Method Not Allowed")
            return
        }
        // Hidden paths (e.g. the .requests download queue, which can contain
        // magnet links) are never served nor listed. Reject every segment
        // that starts with "." so URL-encoded variants cannot slip through.
        if (rel.split('/').any { it.startsWith(".") }) {
            sendText(404, "Not Found", "Not Found")
            return
        }
        // Containment: the target must be the root itself or strictly
        // beneath it. A bare startsWith(root) would also admit same-prefix
        // siblings (root "FlameTV" vs "../FlameTV-secret/file").
        val insideRoot = target.path == rootCanon.path ||
            target.path.startsWith(rootCanon.path + File.separator)
        if (!insideRoot) {
            sendText(403, "Forbidden", "Forbidden")
            return
        }
        if (!target.exists()) {
            sendText(404, "Not Found", "Not Found")
            return
        }
        if (target.isDirectory) {
            sendListing(out, target, method)
            return
        }

        val len = target.length()
        var start = 0L
        var end = len - 1
        var partial = false
        val r = range
        if (r != null && r.startsWith("bytes=")) {
            val spec = r.removePrefix("bytes=").substringBefore(',')
            val a = spec.substringBefore('-')
            val b = spec.substringAfter('-', "")
            if (a.isEmpty()) {
                val n = b.toLongOrNull() ?: 0L
                if (n in 1..len) {
                    start = len - n
                    partial = true
                }
            } else {
                val s = a.toLongOrNull()
                if (s != null) {
                    start = s
                    if (b.isNotEmpty()) end = b.toLongOrNull() ?: end
                    partial = true
                }
            }
        }
        if (partial && (start < 0 || start >= len || end < start)) {
            val extra = mapOf("Content-Range" to "bytes */$len")
            sendHead(416, "Range Not Satisfiable", "text/plain; charset=utf-8", 0, extra)
            out.flush()
            return
        }
        if (partial) end = minOf(end, len - 1)

        val mime = when (target.extension.lowercase()) {
            "mp4", "m4v" -> "video/mp4"
            "mkv" -> "video/x-matroska"
            "webm" -> "video/webm"
            "avi", "divx" -> "video/x-msvideo"
            "mov" -> "video/quicktime"
            "ts", "m2ts", "mts", "vob" -> "video/mp2t"
            "mpg", "mpeg", "m2v" -> "video/mpeg"
            "wmv" -> "video/x-ms-wmv"
            "asf" -> "video/x-ms-asf"
            "flv", "f4v" -> "video/x-flv"
            "3gp" -> "video/3gpp"
            "3g2" -> "video/3gpp2"
            "ogv" -> "video/ogg"
            "rmvb" -> "application/vnd.rn-realmedia-vbr"
            "srt", "vtt", "ass", "ssa", "sub" -> "text/plain; charset=utf-8"
            else -> "application/octet-stream"
        }
        val extra = if (partial) mapOf("Content-Range" to "bytes $start-$end/$len") else emptyMap()
        if (partial) {
            sendHead(206, "Partial Content", mime, end - start + 1, extra)
        } else {
            sendHead(200, "OK", mime, len)
        }
        if (method == "HEAD") {
            out.flush()
            return
        }
        RandomAccessFile(target, "r").use { raf ->
            raf.seek(start)
            val buf = ByteArray(64 * 1024)
            var remaining = end - start + 1
            while (remaining > 0) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val read = raf.read(buf, 0, toRead)
                if (read < 0) break
                out.write(buf, 0, read)
                remaining -= read
            }
        }
        out.flush()
    }

    private fun sendListing(out: BufferedOutputStream, dir: File, method: String) {
        val entries = dir.listFiles()
            ?.filter { !it.name.startsWith(".") }
            ?.sortedWith(
                compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() }
            ) ?: emptyList()
        val sb = StringBuilder()
        sb.append("<!DOCTYPE html><html><head><title>Index</title><meta charset=\"utf-8\"></head><body><h1>Index</h1><ul>\n")
        for (entry in entries) {
            val href = URLEncoder.encode(entry.name, "UTF-8").replace("+", "%20") +
                if (entry.isDirectory) "/" else ""
            val label = entry.name
                .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            sb.append("<li><a href=\"").append(href).append("\">").append(label).append("</a></li>\n")
        }
        sb.append("</ul></body></html>\n")
        val bytes = sb.toString().toByteArray(Charsets.UTF_8)
        val head = StringBuilder()
        head.append("HTTP/1.1 200 OK\r\n")
        head.append("Content-Type: text/html; charset=utf-8\r\n")
        head.append("Content-Length: ").append(bytes.size).append("\r\n")
        head.append("Accept-Ranges: bytes\r\n")
        head.append("Connection: close\r\n\r\n")
        out.write(head.toString().toByteArray(Charsets.UTF_8))
        if (method != "HEAD") out.write(bytes)
        out.flush()
    }

    private fun sendDownloadPage(out: BufferedOutputStream, method: String) {
        val html = """
            <!DOCTYPE html><html><head><title>FlameTV for your TV</title>
            <meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
            <style>body{background:#111;color:#fff;font-family:sans-serif;text-align:center;padding:32px 16px}
            h1{font-size:28px}a.btn{display:inline-block;background:#E50914;color:#fff;font-size:22px;
            padding:16px 28px;border-radius:10px;text-decoration:none;margin:18px 0}
            p{font-size:17px;line-height:1.5;color:#ccc}</style></head><body>
            <h1>FlameTV</h1>
            <p>Install the FlameTV app on this TV:</p>
            <p><a class="btn" href="FlameTV.apk">Download FlameTV.apk</a></p>
            <p>1. Tap Download above and wait for the file.<br>
            2. Open the downloaded file (Downloads folder) and tap <b>Install</b>.<br>
            3. If asked, allow installs from this browser in Settings.<br>
            4. Open FlameTV - it finds this library automatically. No setup, no typing.</p>
            <p>After this one install, future versions download automatically
            from GitHub Releases inside the app.</p>
            </body></html>
        """.trimIndent()
        val bytes = html.toByteArray(Charsets.UTF_8)
        val head = StringBuilder()
        head.append("HTTP/1.1 200 OK\r\n")
        head.append("Content-Type: text/html; charset=utf-8\r\n")
        head.append("Content-Length: ").append(bytes.size).append("\r\n")
        head.append("Connection: close\r\n\r\n")
        out.write(head.toString().toByteArray(Charsets.UTF_8))
        if (method != "HEAD") out.write(bytes)
        out.flush()
    }

    private fun isAuthorized(authorization: String?, user: String, password: String): Boolean {
        if (authorization.isNullOrBlank()) return false
        val encoded = authorization.split(" ", limit = 2)
            .takeIf { it.size == 2 && it[0].equals("Basic", ignoreCase = true) }
            ?.get(1)?.trim() ?: return false
        val provided = try {
            Base64.decode(encoded, Base64.DEFAULT).toString(Charsets.UTF_8)
        } catch (e: Exception) {
            return false
        }
        val expected = "$user:$password"
        return MessageDigest.isEqual(
            provided.toByteArray(Charsets.UTF_8),
            expected.toByteArray(Charsets.UTF_8)
        )
    }

    companion object {
        private const val MAX_CONNECTIONS = 16
        private const val MAX_HEADERS = 100
        private const val MAX_LINE_BYTES = 8 * 1024
    }
}
