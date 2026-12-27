package com.flametv.data.network

import com.flametv.player.StreamCandidate
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Client-side crawler that searches public torrent indexers for a given title
 * and returns [StreamCandidate] magnets/URLs. Runs in parallel with the host's
 * /api/resolve so more sources are available per title.
 *
 * No video bytes are downloaded - only small search HTML/JSON pages are fetched.
 * Magnets are carried as LOCAL_TORRSERVER candidates and are resolved lazily by
 * the host's TorrServer when the candidate is selected
 * ([StreamResolver.resolve] → [StreamClient.start]).
 *
 * All indexers are best-effort: a failing indexer is silently skipped so one
 * dead site never breaks the whole resolution.
 */
class TitleStreamCrawler(
    private val userAgent: String = "Mozilla/5.0 (Linux; Android 14) FlameTV/1.6.78"
) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    /** Search all configured indexers and return merged, deduplicated candidates. */
    suspend fun searchForTitle(
        title: String,
        year: Int? = null,
        season: Int? = null,
        episode: Int? = null,
        maxPerIndexer: Int = 8
    ): List<StreamCandidate> {
        val query = buildQuery(title, year, season, episode)
        if (query.isBlank()) return emptyList()

        val results = mutableListOf<StreamCandidate>()

        // YTS (movies only) - JSON API, reliable.
        if (season == null) {
            results += runCatching { searchYts(query, maxPerIndexer) }.getOrDefault(emptyList())
        }
        // 1337x (general) - HTML scraping.
        results += runCatching { search1337x(query, maxPerIndexer) }.getOrDefault(emptyList())
        // EZTV (TV shows) - HTML scraping.
        if (season != null) {
            results += runCatching { searchEztv(query, maxPerIndexer) }.getOrDefault(emptyList())
        }

        // Deduplicate by magnet or URL, keeping the first (highest-ranked) occurrence.
        val seen = LinkedHashSet<String>()
        return results.filter { c ->
            val key = c.magnet?.takeIf { it.isNotBlank() }?.let { "magnet:$it" }
                ?: c.url?.takeIf { it.isNotBlank() }?.let { "url:$it" }
                ?: "label:${c.label.lowercase()}"
            seen.add(key)
        }
    }

    private fun buildQuery(
        title: String,
        year: Int?,
        season: Int?,
        episode: Int?
    ): String {
        val parts = mutableListOf<String>()
        parts.add(title)
        if (year != null) parts.add(year.toString())
        if (season != null) parts.add("S${season.toString().padStart(2, '0')}")
        if (episode != null) parts.add("E${episode.toString().padStart(2, '0')}")
        return parts.joinToString(" ")
    }

    // ------------------------------------------------------------------
    // YTS (movies) - https://yts.mx / movies-api.accel.li
    // ------------------------------------------------------------------
    private suspend fun searchYts(query: String, limit: Int): List<StreamCandidate> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://movies-api.accel.li/api/v2/list_movies.json" +
            "?query_term=$encoded&sort_by=download_count&order_by=desc&limit=$limit"
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", userAgent)
            .build()
        return client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) emptyList()
            else {
                val body = resp.body?.string().orEmpty()
                val root = org.json.JSONObject(body)
                val data = root.optJSONObject("data") ?: return@use emptyList()
                val movies = data.optJSONArray("movies") ?: return@use emptyList()
                val out = mutableListOf<StreamCandidate>()
                for (i in 0 until movies.length()) {
                    val m = movies.optJSONObject(i) ?: continue
                    val title = m.optString("title_english").ifBlank { m.optString("title") }
                        .ifBlank { continue }
                    val year = m.optInt("year", 0)
                    val quality = m.optString("quality", "").takeIf { it.isNotBlank() } ?: "1080p"
                    val sizeStr = m.optString("size", "0")
                    val sizeBytes = parseSize(sizeStr)
                    m.optJSONArray("torrents")?.let { torrents ->
                        for (j in 0 until torrents.length()) {
                            val t = torrents.optJSONObject(j) ?: continue
                            val magnet = t.optString("url", "")
                                .takeIf { it.startsWith("magnet:") } ?: continue
                            val tQuality = t.optString("quality", quality)
                            val seeds = t.optInt("seeds", -1)
                            val peers = t.optInt("peers", -1)
                            out.add(StreamCandidate(
                                label = "YTS · $title ($year) · $tQuality",
                                kind = StreamCandidate.Kind.LOCAL_TORRSERVER,
                                magnet = magnet,
                                quality = tQuality,
                                seeders = seeds,
                                peers = peers,
                                sizeBytes = sizeBytes,
                                language = "en"
                            ))
                        }
                    }
                }
                out
            }
        }
    }

    // ------------------------------------------------------------------
    // 1337x (general) - https://1337x.to
    // ------------------------------------------------------------------
    private suspend fun search1337x(query: String, limit: Int): List<StreamCandidate> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://1337x.to/search/$encoded/1/"
        val request = Request.Builder()
            .url(url)
            .header("Accept", "text/html")
            .header("User-Agent", userAgent)
            .build()
        return client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) emptyList()
            else {
                val body = resp.body?.string().orEmpty()
                val doc = Jsoup.parse(body, url)
                val out = mutableListOf<StreamCandidate>()
                doc.select("table tbody tr").forEach { row ->
                    if (out.size >= limit) return@forEach
                    val magnet = row.select("a[href^=magnet:]").first()?.attr("href") ?: return@forEach
                    val titleEl = row.select("td.coll-1 a").last() ?: return@forEach
                    val title = titleEl.text().takeIf { it.isNotBlank() } ?: return@forEach
                    val sizeText = row.select("td.coll-4").first()?.text().orEmpty()
                    val seedsText = row.select("td.coll-2").first()?.text().orEmpty()
                    val peersText = row.select("td.coll-3").first()?.text().orEmpty()
                    val quality = extractQuality(title)
                    out.add(StreamCandidate(
                        label = "1337x · $title · $quality",
                        kind = StreamCandidate.Kind.LOCAL_TORRSERVER,
                        magnet = magnet,
                        quality = quality,
                        seeders = seedsText.toIntOrNull() ?: -1,
                        peers = peersText.toIntOrNull() ?: -1,
                        sizeBytes = parseSize(sizeText),
                        language = "en"
                    ))
                }
                out
            }
        }
    }

    // ------------------------------------------------------------------
    // EZTV (TV shows) - https://eztv.re
    // ------------------------------------------------------------------
    private suspend fun searchEztv(query: String, limit: Int): List<StreamCandidate> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://eztv.re/search/$encoded"
        val request = Request.Builder()
            .url(url)
            .header("Accept", "text/html")
            .header("User-Agent", userAgent)
            .build()
        return client.newCall(request).execute().use { resp ->
            if (!resp.isSuccessful) emptyList()
            else {
                val body = resp.body?.string().orEmpty()
                val doc = Jsoup.parse(body, url)
                val out = mutableListOf<StreamCandidate>()
                doc.select("table.forum_header_border tr").forEach { row ->
                    if (out.size >= limit) return@forEach
                    val magnet = row.select("a[href^=magnet:]").first()?.attr("href") ?: return@forEach
                    val titleEl = row.select("td a").first() ?: return@forEach
                    val title = titleEl.text().takeIf { it.isNotBlank() } ?: return@forEach
                    val seedsText = row.select("td").last()?.text().orEmpty()
                    val quality = extractQuality(title)
                    out.add(StreamCandidate(
                        label = "EZTV · $title · $quality",
                        kind = StreamCandidate.Kind.LOCAL_TORRSERVER,
                        magnet = magnet,
                        quality = quality,
                        seeders = seedsText.toIntOrNull() ?: -1,
                        peers = -1,
                        sizeBytes = 0L,
                        language = "en"
                    ))
                }
                out
            }
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------
    private fun extractQuality(text: String): String {
        val t = text.lowercase()
        return when {
            Regex("\\b(2160p|4k|uhd)\\b").containsMatchIn(t) -> "4K"
            Regex("\\b1080p\\b").containsMatchIn(t) -> "1080p"
            Regex("\\b720p\\b").containsMatchIn(t) -> "720p"
            Regex("\\b480p\\b").containsMatchIn(t) -> "480p"
            Regex("\\b360p\\b").containsMatchIn(t) -> "360p"
            else -> "1080p"
        }
    }

    private fun parseSize(text: String): Long {
        val m = Regex("(\\d+(?:[.,]\\d+)?)\\s*(gb|gib|mb|mib|tb|tib)", RegexOption.IGNORE_CASE)
            .find(text) ?: return 0L
        val value = m.groupValues[1].replace(',', '.').toDoubleOrNull() ?: 0.0
        val multiplier = when (m.groupValues[2].lowercase()) {
            "gb", "gib" -> 1024L * 1024 * 1024
            "mb", "mib" -> 1024L * 1024
            "tb", "tib" -> 1024L * 1024 * 1024 * 1024
            else -> 1024L
        }
        return (value * multiplier).toLong()
    }
}
