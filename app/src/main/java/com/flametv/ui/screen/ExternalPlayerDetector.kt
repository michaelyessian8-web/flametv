package com.flametv.ui.screen

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri

/**
 * Information about an external video player app installed on the device.
 */
data class ExternalVideoPlayer(
    val packageName: String,
    val displayName: String,
    val canHandleMime: (String) -> Boolean = { true }
)

/**
 * Detect installed external video players (Kodi, VLC, etc.) that can
 * handle the given media URL.
 */
object ExternalPlayerDetector {

    /** Known external video player packages. */
    private val EXTERNAL_PLAYERS = listOf(
        ExternalVideoPlayer("org.videolan.vlc", "VLC"),
        ExternalVideoPlayer("com.mxtech.videoplayer.ad", "MX Player"),
        ExternalVideoPlayer("com.mxtech.videoplayer.pro", "MX Player Pro"),
        ExternalVideoPlayer("org.xbmc.kodi", "Kodi"),
        ExternalVideoPlayer("com.google.android.apps.youtube", "YouTube"),
        ExternalVideoPlayer("com.google.android.videos", "Google TV"),
        ExternalVideoPlayer("com.samsung.android.video", "Samsung Video"),
        ExternalVideoPlayer("com.lge.videoplayer", "LG Video")
    )

    /** Check if any external video player is installed. */
    fun availablePlayers(context: Context): List<ExternalVideoPlayer> {
        return EXTERNAL_PLAYERS.filter { it ->
            isPackageInstalled(context, it.packageName)
        }
    }

    /** Check if a specific package is installed. */
    fun isPackageInstalled(context: Context, packageName: String): Boolean {
        return try {
            context.packageManager.getPackageInfo(packageName, 0)
            true
        } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
            false
        }
    }

    /** Open the URL in the best installed external player (Kodi first, then VLC). */
    fun openInBestInstalledPlayer(context: Context, url: String): Boolean {
        val players = availablePlayers(context)
        // Prefer Kodi (smart TV box) first, then MX Player Pro, MX Player, then VLC
        val ordered = players.sortedWith(compareBy(
            { it.displayName != "Kodi" },
            { it.displayName != "MX Player Pro" },
            { it.displayName != "MX Player" },
            { it.displayName == "VLC" }
        ))
        for (player in ordered) {
            if (openInPlayer(context, url, player.packageName)) return true
        }
        return false
    }

    /** Open the URL in the given external player package. */
    fun openInPlayer(context: Context, url: String, packageName: String): Boolean {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            data = Uri.parse(url)
            type = "video/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            setPackage(packageName)
        }
        return try {
            context.startActivity(intent)
            true
        } catch (_: Exception) {
            // Try chooser fallback
            val chooser = Intent.createChooser(intent, "Open with video player")
            try {
                context.startActivity(chooser)
                true
            } catch (_: Exception) {
                false
            }
        }
    }
}
