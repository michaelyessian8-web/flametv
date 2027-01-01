package com.flametv.update

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.flametv.data.network.PrivateHosts
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import com.flametv.server.AppNet
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

data class ReleaseInfo(
    val tagName: String,
    val apkUrl: String,
    val apkName: String,
    /** SHA-256 hex digest from the release asset, when GitHub provides one. */
    val sha256: String? = null,
    /** Release asset size in bytes when GitHub provides it (-1 = unknown). */
    val apkSize: Long = -1,
    /** True when discovered via the phone LAN/direct-link mirror manifest
     *  (no GitHub round-trip): eligible for fully automatic download. */
    val fromLanMirror: Boolean = false
)

/**
 * In-app auto-update from GitHub Releases: install FlameTV once, then every
 * future release tagged vX.Y.Z is detected automatically (checked on launch,
 * throttled in the ViewModel), downloaded over the internet in the
 * background, and installed with a single tap. Android never allows truly
 * silent installs for regular apps - the final system install confirmation
 * is the one unavoidable tap.
 */
object UpdateChecker {

    private const val REPO = "michaelyessian8-web/flametv"
    private const val LATEST_RELEASE_URL = "https://api.github.com/repos/$REPO/releases/latest"

    /** Update downloads may only ever come from GitHub over HTTPS. */
    private val ALLOWED_HOSTS = setOf(
        "github.com",
        "api.github.com",
        "objects.githubusercontent.com",
        "release-assets.githubusercontent.com"
    )
    private const val MAX_APK_BYTES = 300L * 1024 * 1024

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .proxySelector(AppNet.proxySelector)
        // Network interceptor sees every redirect hop too: refuse any
        // hop that is not HTTPS to an allowed GitHub host, so a hostile
        // or compromised redirect can never steer the APK download.
        .addNetworkInterceptor { chain ->
            val url = chain.request().url
            if (!url.isHttps || url.host !in ALLOWED_HOSTS) {
                throw IOException("Refusing update download from ${url.scheme}://${url.host}")
            }
            chain.proceed(chain.request())
        }
        .build()

    /**
     * Fast path: the same release APK mirrored on the home phone's LAN
     * server (:8000/FlameTV.apk). Local download is orders of magnitude
     * faster than GitHub over the WAN/VPN. Strictly private hosts only,
     * checked on every redirect hop; the downloaded file must still pass
     * the release SHA-256 (and size, when known) before it is used, and
     * any failure falls back to the GitHub download.
     */
    private val lanClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .proxySelector(AppNet.proxySelector)
        .addNetworkInterceptor { chain ->
            val url = chain.request().url
            if (url.scheme !in setOf("http", "https") || !PrivateHosts.isPrivateOrLoopback(url.host)) {
                throw IOException("Refusing LAN update download from ${url.scheme}://${url.host}")
            }
            chain.proceed(chain.request())
        }
        .build()

    /** "<base>/FlameTV.apk" on port 8000 for a private/LAN base URL, else null. */
    private fun lanApkUrl(base: String): String? {
        val url = base.trim().trimEnd('/').toHttpUrlOrNull() ?: return null
        if (!PrivateHosts.isPrivateOrLoopback(url.host)) return null
        return url.newBuilder().port(8000).encodedPath("/FlameTV.apk").build().toString()
    }

    /** "<base>/flametv-version.json" on port 8000 for a private/LAN base, else null. */
    private fun lanManifestUrl(base: String): String? {
        val url = base.trim().trimEnd('/').toHttpUrlOrNull() ?: return null
        if (!PrivateHosts.isPrivateOrLoopback(url.host)) return null
        return url.newBuilder().port(8000).encodedPath("/flametv-version.json").build().toString()
    }

    /**
     * Latest release according to the phone LAN server's mirror manifest
     * (GET /flametv-version.json on :8000) - no DNS or internet needed, so
     * update checks work on devices whose DNS is broken (e.g. a TV whose
     * resolver fails) as long as the phone server is reachable by IP.
     * Returns a ReleaseInfo with a blank apkUrl (the download comes from
     * the LAN mirror; its SHA-256 from the manifest is still enforced).
     * Call from IO.
     */
    fun fetchLanRelease(lanBaseUrls: List<String>): ReleaseInfo? {
        for (base in lanBaseUrls) {
            val url = lanManifestUrl(base) ?: continue
            try {
                val body = Request.Builder()
                    .url(url)
                    .header("User-Agent", "FlameTV-Updater")
                    .build().let { req ->
                        lanClient.newCall(req).execute().use { resp ->
                            if (!resp.isSuccessful) null else resp.body?.string()
                        }
                    } ?: continue
                val json = JSONObject(body)
                if (!json.optBoolean("ok", false)) continue
                val version = json.optString("versionName")
                if (version.isBlank()) continue
                val sha = json.optString("sha256").lowercase()
                    .takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
                val size = json.optLong("size", -1L).takeIf { it > 0 } ?: -1L
                return ReleaseInfo(
                    tagName = "v$version",
                    apkUrl = "",
                    apkName = "FlameTV.apk",
                    sha256 = sha,
                    apkSize = size,
                    fromLanMirror = true
                )
            } catch (e: Exception) {
                // Mirror unreachable (server off, wrong IP): try next base.
            }
        }
        return null
    }

    private fun isAllowedUpdateUrl(raw: String): Boolean {
        val url = raw.toHttpUrlOrNull() ?: return false
        return url.isHttps && url.host in ALLOWED_HOSTS
    }

    /** Latest release with an .apk asset, or null when none/unreachable. Call from IO. */
    fun fetchLatest(): ReleaseInfo? {
        val body = Request.Builder()
            .url(LATEST_RELEASE_URL)
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "FlameTV-Updater")
            .build().let { req ->
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return null
                    resp.body?.string()
                }
            } ?: return null
        val json = JSONObject(body)
        val tag = json.optString("tag_name")
        if (tag.isBlank()) return null
        val assets = json.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            // Basename only: a crafted asset name must never become a path.
            val name = File(asset.optString("name")).name
            val url = asset.optString("browser_download_url")
            if (name.endsWith(".apk", ignoreCase = true) && isAllowedUpdateUrl(url)) {
                // GitHub publishes "sha256:<hex>" digests for release assets.
                val digest = asset.optString("digest").substringAfter(':', "").lowercase()
                val sha256 = digest.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
                val size = asset.optLong("size", -1L).takeIf { it > 0 } ?: -1L
                return ReleaseInfo(tagName = tag, apkUrl = url, apkName = name, sha256 = sha256, apkSize = size)
            }
        }
        return null
    }

    fun isNewer(latestTag: String, currentVersion: String): Boolean {
        fun parts(s: String): List<Int> =
            s.trim().lowercase().removePrefix("v").substringBefore('-')
                .split('.')
                .map { it.filter { ch -> ch.isDigit() }.toIntOrNull() ?: 0 }
        val a = parts(latestTag)
        val b = parts(currentVersion)
        val n = maxOf(a.size, b.size)
        for (i in 0 until n) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    fun canInstall(context: Context): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O ||
            context.packageManager.canRequestPackageInstalls()
    }

    fun openInstallPermissionSettings(context: Context) {
        try {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:" + context.packageName)
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (e: Exception) {
            // Settings screen unavailable; user can enable installs manually.
        }
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                digest.update(buf, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /**
     * Streams [url] into [tmpFile] with [httpClient], returning the
     * SHA-256 hex digest and byte count of what was written.
     */
    private fun streamToFile(
        httpClient: OkHttpClient,
        url: String,
        tmpFile: File,
        onProgress: (Float) -> Unit
    ): Pair<String, Long> {
        val digest = MessageDigest.getInstance("SHA-256")
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "FlameTV-Updater")
            .build()
        var copied = 0L
        httpClient.newCall(req).execute().use { resp ->
            check(resp.isSuccessful) { "Download failed: HTTP ${resp.code}" }
            val body = resp.body ?: error("Empty response")
            val total = body.contentLength().takeIf { it > 0 } ?: -1L
            check(total <= MAX_APK_BYTES) { "Update too large, refusing" }
            body.byteStream().use { input ->
                tmpFile.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buf)
                        if (read < 0) break
                        output.write(buf, 0, read)
                        digest.update(buf, 0, read)
                        copied += read
                        check(copied <= MAX_APK_BYTES) { "Update too large, refusing" }
                        if (total > 0) onProgress((copied.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        return sha to copied
    }

    /**
     * Downloads the release APK into cache/updates. Call from IO.
     * Tries the LAN mirror(s) in [lanBaseUrls] first (fast, local), then
     * the GitHub release URL. Downloads to a .part file, verifies the
     * release SHA-256 (when published) and size (when known), then
     * atomically renames into place - a tampered, truncated or
     * poisoned-cache APK is never installed. A cached file is only
     * reused when it matches the expected digest.
     * Method-level serialization via a private lock keeps concurrent
     * launch/resume predownload and user-triggered installs from racing.
     */
    private val _downloadLock = Any()
    fun downloadApk(
        context: Context,
        release: ReleaseInfo,
        lanBaseUrls: List<String> = emptyList(),
        onProgress: (Float) -> Unit
    ): File = synchronized(_downloadLock) {
        // Blank apkUrl = discovered via the LAN manifest (no GitHub URL
        // known); the LAN mirror candidates below are then the only
        // sources, still fully verified (manifest SHA-256 + signer).
        require(release.apkUrl.isBlank() || isAllowedUpdateUrl(release.apkUrl)) {
            "Refusing update from untrusted URL"
        }
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        val safeName = File(release.apkName).name
            .takeIf { it.endsWith(".apk", ignoreCase = true) }
            ?: "FlameTV-${release.tagName}.apk"
        val outFile = File(dir, safeName)
        if (outFile.exists() && outFile.length() > 0) {
            val expected = release.sha256
            val digestOk = expected == null || sha256Hex(outFile).equals(expected, ignoreCase = true)
            val lanOk = !release.fromLanMirror || lanApkMatchesRelease(context, outFile, release)
            if (digestOk && lanOk) {
                onProgress(1f)
                return outFile
            }
            outFile.delete() // cached copy does not match the release: refetch
        }
        val tmpFile = File(dir, "$safeName.part")

        // Ordered candidates: LAN mirrors first (private hosts only),
        // GitHub last. Each must pass verification appropriate to its
        // source (see below).
        val candidates = mutableListOf<Triple<OkHttpClient, String, Boolean>>()
        lanBaseUrls.forEach { base ->
            lanApkUrl(base)?.let { candidates += Triple(lanClient, it, true) }
        }
        if (release.apkUrl.isNotBlank()) {
            candidates += Triple(client, release.apkUrl, false)
        }

        var lastError: Exception? = null
        for ((httpClient, url, isLan) in candidates) {
            if (tmpFile.exists()) tmpFile.delete()
            try {
                val (actualSha, bytes) = streamToFile(httpClient, url, tmpFile, onProgress)
                val expected = release.sha256
                if (expected != null) {
                    check(actualSha.equals(expected, ignoreCase = true)) {
                        "Update checksum mismatch - refusing to install"
                    }
                }
                if (isLan) {
                    // Our releases publish no digest, and the LAN mirror
                    // is built by a different CI run than the release
                    // asset, so it is never byte-identical (size/hash
                    // equality would always fail and force the slow
                    // GitHub path). Accept it only when it is provably
                    // the same build: signed by the same key as the
                    // installed app and versionName equal to the tag.
                    check(lanApkMatchesRelease(context, tmpFile, release)) {
                        "LAN update signer/version mismatch - refusing to install"
                    }
                } else if (expected == null) {
                    check(release.apkSize <= 0 || bytes == release.apkSize) {
                        "Update size mismatch - incomplete download, refusing to install"
                    }
                }
                if (!tmpFile.renameTo(outFile)) {
                    tmpFile.copyTo(outFile, overwrite = true)
                    tmpFile.delete()
                }
                onProgress(1f)
                return outFile
            } catch (e: Exception) {
                // Wrong/stale mirror, dropped connection, checksum or
                // size mismatch: discard and try the next source.
                tmpFile.delete()
                lastError = e
                onProgress(0f)
            }
        }
        throw lastError ?: IOException("Update download failed")
    }

    fun install(context: Context, apk: File) {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    /** versionName embedded in an APK file (for LAN-mirror verification). */
    private fun apkVersionName(context: Context, apk: File): String? {
        return try {
            context.packageManager.getPackageArchiveInfo(apk.absolutePath, 0)?.versionName
        } catch (e: Exception) {
            null
        }
    }

    /** LAN copies must be signed by the installed app's key and carry the
     *  requested release version (the manifest hash/size may be from a
     *  different CI run, so identity is signer + versionName). */
    private fun lanApkMatchesRelease(context: Context, apk: File, release: ReleaseInfo): Boolean {
        if (!hasMatchingSigner(context, apk)) return false
        val v = apkVersionName(context, apk) ?: return false
        return v.equals(release.tagName.removePrefix("v"), ignoreCase = true)
    }

    /**
     * True when [apk] is signed by the same certificate as the installed app.
     * Android refuses in-place updates across signing keys, so the caller uses
     * this to explain the one-time uninstall instead of failing opaquely.
     */
    fun hasMatchingSigner(context: Context, apk: File): Boolean {
        val pm = context.packageManager
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val archive = pm.getPackageArchiveInfo(
                    apk.absolutePath, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
                ) ?: return false
                val theirs = archive.signingInfo?.apkContentsSigners
                    ?.map { it.toCharsString() }?.toSet().orEmpty()
                val ours = pm.getPackageInfo(
                    context.packageName, android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES
                ).signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet().orEmpty()
                theirs.isNotEmpty() && theirs == ours
            } else {
                @Suppress("DEPRECATION")
                val archive = pm.getPackageArchiveInfo(
                    apk.absolutePath, android.content.pm.PackageManager.GET_SIGNATURES
                ) ?: return false
                @Suppress("DEPRECATION")
                val theirs = archive.signatures?.map { it.toCharsString() }?.toSet().orEmpty()
                @Suppress("DEPRECATION")
                val ours = pm.getPackageInfo(
                    context.packageName, android.content.pm.PackageManager.GET_SIGNATURES
                ).signatures?.map { it.toCharsString() }?.toSet().orEmpty()
                theirs.isNotEmpty() && theirs == ours
            }
        } catch (e: Exception) {
            false
        }
    }
}
