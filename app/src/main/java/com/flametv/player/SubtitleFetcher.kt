package com.flametv.player

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Fetches free subtitles from the Stremio OpenSubtitles v3 endpoints
 * (no API key required) and caches them under cacheDir/subs with a 24h / 10MB
 * eviction policy so low-storage streaming devices never run out of space.
 */
object SubtitleFetcher {

    private const val MOVIE_URL = "https://opensubtitles-v3.strem.io/subtitles/movie/%s.json"
    private const val SERIES_URL = "https://opensubtitles-v3.strem.io/subtitles/series/%s:%d:%d.json"

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    data class Subtitle(val id: String, val url: String, val lang: String)

    fun subsDir(context: Context): File = File(context.cacheDir, "subs").apply { mkdirs() }

    fun cleanup(context: Context) {
        val dir = subsDir(context)
        val now = System.currentTimeMillis()
        val files = dir.listFiles() ?: return
        // Evict files older than 24h
        for (f in files) {
            if (now - f.lastModified() > 24 * 60 * 60 * 1000L) f.delete()
        }
        // Cap total size at 10 MB (evict oldest first)
        val remaining = dir.listFiles()?.sortedBy { it.lastModified() } ?: return
        var total = remaining.sumOf { it.length() }
        val cap = 10 * 1024 * 1024L
        for (f in remaining) {
            if (total <= cap) break
            total -= f.length()
            f.delete()
        }
    }

    suspend fun fetch(context: Context, imdbId: String?, season: Int = 0, episode: Int = 0): List<Subtitle> =
        withContext(Dispatchers.IO) {
            cleanup(context)
            if (imdbId.isNullOrBlank()) return@withContext emptyList()
            val url = if (season > 0 && episode > 0)
                SERIES_URL.format(imdbId, season, episode)
            else MOVIE_URL.format(imdbId)
            try {
                val req = Request.Builder().url(url).build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) return@withContext emptyList()
                    val body = resp.body?.string() ?: return@withContext emptyList()
                    val json = JSONObject(body)
                    val arr = json.optJSONArray("subtitles") ?: return@withContext emptyList()
                    val out = mutableListOf<Subtitle>()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val sUrl = o.optString("url", "")
                        if (sUrl.isBlank()) continue
                        val lang = o.optString("lang", o.optString("language", ""))
                        out.add(Subtitle(o.optString("id", "$i"), sUrl, lang))
                    }
                    // rank: English first, then .srt/.vtt
                    out.sortedWith(compareByDescending<Subtitle> { it.lang.equals("eng", true) || it.lang.equals("en", true) }
                        .thenByDescending { it.url.endsWith(".srt", true) || it.url.endsWith(".vtt", true) })
                }
            } catch (e: Exception) {
                android.util.Log.w("SubtitleFetcher", "fetch failed: ${e.message}")
                emptyList()
            }
        }

    suspend fun download(context: Context, sub: Subtitle): File? = withContext(Dispatchers.IO) {
        try {
            val dir = subsDir(context)
            val ext = if (sub.url.endsWith(".vtt", true)) "vtt" else "srt"
            val f = File(dir, "${sub.id}.$ext")
            if (f.exists() && f.length() > 0) return@withContext f
            val req = Request.Builder().url(sub.url).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@withContext null
                f.writeBytes(resp.body?.bytes() ?: return@withContext null)
            }
            f
        } catch (e: Exception) {
            android.util.Log.w("SubtitleFetcher", "download failed: ${e.message}")
            null
        }
    }
}
PY
echo done