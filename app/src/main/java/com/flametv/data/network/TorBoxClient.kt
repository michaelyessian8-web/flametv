package com.flametv.data.network

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import com.flametv.server.AppNet
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Direct client-side TorBox integration. Talks straight to api.torbox.app
 * so FlameTV can stream TorBox cloud videos even when the Debian host is off.
 */
object TorBoxClient {

    const val BASE = "https://api.torbox.app"
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .proxySelector(AppNet.proxySelector)
        .build()

    private fun authHeader(apiKey: String) = "Bearer $apiKey"

    /** A single file entry inside a TorBox torrent. */
    data class TorBoxFile(
        val id: Int,
        val name: String,
        val size: Long,
        val mimeType: String
    )

    /** A TorBox torrent item with its files. */
    data class TorBoxItem(
        val id: Int,
        val name: String,
        val hash: String,
        val downloadState: String,
        val downloadPresent: Boolean,
        val files: List<TorBoxFile>,
        val downloadFinished: Boolean = false,
        val posterPath: String? = null,
        /** AI/TMDB-cleaned display title (falls back to [name] when blank). */
        val displayTitle: String = "",
        /** Show/movie title without the SxxExx suffix, used to group episodes. */
        val showTitle: String = "",
        /** Unique positive id for library cards (episodes share [id] = torrent id). */
        val cardId: Int = 0
    ) {
        /** Ready to stream: cached cloud hit or a completed download. */
        val isReady: Boolean
            get() = downloadPresent || downloadFinished ||
                downloadState in setOf("cached", "completed", "downloaded")
    }

    private val VIDEO_EXTS = setOf("mp4", "mkv", "avi", "mov", "webm", "m4v", "ts")

    private fun isVideo(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in VIDEO_EXTS
    }

    /** Pick the easiest-to-play file from a multi-file TorBox torrent.
     *  MP4/AAC releases win ties; surround MKV files remain playable via the
     *  bundled Media3 FFmpeg audio decoder. */
    fun bestPlaybackFile(files: List<TorBoxFile>): TorBoxFile? {
        if (files.isEmpty()) return null
        var best = files.first()
        var bestScore = filePlaybackScore(best.name)
        for (file in files.drop(1)) {
            val score = filePlaybackScore(file.name)
            if (score > bestScore) {
                best = file
                bestScore = score
            }
        }
        return best
    }

    private fun filePlaybackScore(name: String): Int {
        val lower = name.lowercase()
        val tokens = lower.split(Regex("[^a-z0-9]+"))
        var score = 0
        if ("sample" in tokens) score -= 10
        if (lower.endsWith(".mp4")) score += 2
        if (tokens.any { it == "aac" || it.startsWith("aac") || it == "m4a" }) score += 1
        return score
    }

    /** Parse a TorBox /mylist JSON response into cloud items. */
    private fun parseLibrary(body: String): List<TorBoxItem> {
        if (body.isBlank()) return emptyList()
        return try {
                val json = JSONObject(body)
                if (!json.optBoolean("success", true)) return emptyList()
                val data = json.opt("data")
                val list = when (data) {
                    is JSONArray -> data
                    is JSONObject -> data.optJSONArray("items") ?: JSONArray()
                    else -> JSONArray()
                }
                val out = mutableListOf<TorBoxItem>()
                for (i in 0 until list.length()) {
                    val o = list.optJSONObject(i) ?: continue
                    val id = o.optInt("id", -1)
                    if (id < 0) continue
                    val name = o.optString("name", o.optString("title", "Unknown"))
                    val hash = o.optString("hash", "")
                    // TorBox mylist: items have download_state which can be
                    // "cached", "completed", etc. Files may be null until
                    // download finishes, but cached items should have files.
                    val downloadState = o.optString("download_state", "").lowercase()
                    val downloadPresent = o.optBoolean("download_present", false)
                    val downloadFinished = o.optBoolean("download_finished", false)
                    // Show ALL items including queued/downloading/cached
                    val filesArr = o.optJSONArray("files")
                    val files = mutableListOf<TorBoxFile>()
                    if (filesArr != null) {
                        for (j in 0 until filesArr.length()) {
                            val f = filesArr.optJSONObject(j) ?: continue
                            val fid = f.optInt("id", -1)
                            if (fid < 0) continue
                            val fname = f.optString("name", f.optString("short_name", ""))
                            if (!isVideo(fname)) continue
                            files.add(TorBoxFile(
                                id = fid,
                                name = fname,
                                size = f.optLong("size", 0L),
                                mimeType = f.optString("mimetype", "")
                            ))
                        }
                    }
                    // Show every item - cached ones stream directly, queued ones
                    // can be downloaded via TorBox.
                    out.add(TorBoxItem(id, name, hash, downloadState, downloadPresent, files, downloadFinished))
                }
                out
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Fetch the user's TorBox torrent list directly. */
    fun getLibrary(apiKey: String): List<TorBoxItem> {
        if (apiKey.isBlank()) return emptyList()
        return try {
            val req = Request.Builder()
                .url("$BASE/v1/api/torrents/mylist")
                .header("Authorization", authHeader(apiKey))
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList()
                parseLibrary(resp.body?.string().orEmpty())
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** Fetch the cloud list via the FlameTV host (works on TVs/phones whose
     *  own link has no outbound internet). Returns items + the host's key. */
    fun getLibraryFromHost(baseUrl: String): Pair<List<TorBoxItem>, String> {
        val base = baseUrl.trim().trimEnd('/')
        if (base.isBlank()) return emptyList<TorBoxItem>() to ""
        return try {
            val req = Request.Builder()
                .url("$base/api/torbox/library")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return emptyList<TorBoxItem>() to ""
                val body = resp.body?.string().orEmpty()
                val json = JSONObject(body)
                if (!json.optBoolean("ok", false)) return emptyList<TorBoxItem>() to ""
                parseLibrary(body) to json.optString("key", "").trim()
            }
        } catch (e: Exception) {
            emptyList<TorBoxItem>() to ""
        }
    }

    /** Add a magnet/torrent to TorBox. Returns torrent_id or null. */
    fun addMagnet(apiKey: String, magnet: String): Int? {
        if (apiKey.isBlank() || magnet.isBlank()) return null
        return try {
            val body = FormBody.Builder()
                .add("magnet", magnet)
                .build()
            val req = Request.Builder()
                .url("$BASE/v1/api/torrents/createtorrent")
                .header("Authorization", authHeader(apiKey))
                .post(body)
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val json = JSONObject(resp.body?.string().orEmpty())
                if (!json.optBoolean("success", true)) return null
                val data = json.opt("data")
                when (data) {
                    is JSONObject -> data.optInt("torrent_id", data.optInt("id", -1)).takeIf { it >= 0 }
                    is Int -> data
                    else -> null
                }
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Build a direct permalink playback URL (redirect=true). */
    fun playbackUrl(apiKey: String, torrentId: Int, fileId: Int): String {
        return "$BASE/v1/api/torrents/requestdl?token=$apiKey&torrent_id=$torrentId&file_id=$fileId&redirect=true"
    }

    /** Build a zip permalink for torrents with no file_id (redirect=true). */
    fun playbackUrlZip(apiKey: String, torrentId: Int): String {
        return "$BASE/v1/api/torrents/requestdl?token=$apiKey&torrent_id=$torrentId&zip_link=true&redirect=true"
    }

    /** TMDB poster path lookup by title. Returns poster_path or null. */
    fun tmdbPosterPath(tmdbApiKey: String, title: String): String? {
        if (tmdbApiKey.isBlank() || title.isBlank()) return null
        return try {
            val encoded = java.net.URLEncoder.encode(title, "UTF-8")
            val url = "https://api.themoviedb.org/3/search/multi?api_key=$tmdbApiKey&query=$encoded&include_adult=false&language=en-US"
            val req = Request.Builder().url(url).header("User-Agent", "FlameTV/1.6").get().build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val json = JSONObject(resp.body?.string().orEmpty())
                val results = json.optJSONArray("results")
                if (results == null || results.length() == 0) return null
                // Find first result with a poster_path
                for (i in 0 until results.length()) {
                    val item = results.optJSONObject(i) ?: continue
                    val poster = item.optString("poster_path", null)
                    if (poster.isNotEmpty()) return poster
                }
                null
            }
        } catch (e: Exception) {
            null
        }
    }
}