package com.flametv.data.network

import com.flametv.server.AppNet
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Keyless catalogue providers that sit ALONGSIDE TMDB in Discover.
 *
 * TMDB stays the primary full database; these add their own rails so more
 * titles are browsable/streamable even when TMDB results are exhausted:
 *  - YTS (movies-api.accel.li) popular movies, sorted by download count.
 *  - TVmaze shows (no key, no account).
 *
 * Provider ids are namespaced into the Int id space (YTS &gt;= 1.4e9,
 * TVmaze &gt;= 1.5e9) so they can never collide with a TMDB id. Playback
 * only needs title + year (the host resolver searches by those), so
 * streaming works exactly like a TMDB title.
 */
object ExternalCatalog {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .proxySelector(AppNet.proxySelector)
        .build()

    private fun getJson(url: String): String {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) FlameTV/1.4.9")
            .build()
        client.newCall(request).execute().use { response ->
            val body = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw IllegalStateException("Provider ${response.code}")
            }
            return body
        }
    }

    /** Most-downloaded YTS movies. [page] is 1-based. */
    fun ytsMovies(page: Int = 1, limit: Int = 50): List<TmdbItem> {
        val url = "https://movies-api.accel.li/api/v2/list_movies.json" +
            "?sort_by=download_count&order_by=desc&limit=$limit&page=$page"
        val root = JSONObject(getJson(url))
        val data = root.optJSONObject("data") ?: return emptyList()
        val movies: JSONArray = data.optJSONArray("movies") ?: return emptyList()
        val items = ArrayList<TmdbItem>()
        for (i in 0 until movies.length()) {
            val movie = movies.optJSONObject(i) ?: continue
            val ytsId = movie.optInt("id", 0)
            if (ytsId <= 0) continue
            val title = movie.optString("title_english").ifBlank {
                movie.optString("title")
            }
            if (title.isBlank()) continue
            val year = movie.optInt("year", 0)
            items.add(
                TmdbItem(
                    id = 1_400_000_000 + (ytsId % 100_000_000),
                    mediaType = "movie",
                    title = title,
                    overview = movie.optString("synopsis"),
                    posterPath = movie.optString("large_cover_image").ifBlank {
                        movie.optString("medium_cover_image")
                    },
                    voteAverage = movie.optDouble("rating", 0.0).toFloat(),
                    releaseDate = if (year > 0) "$year-01-01" else null
                )
            )
        }
        return items
    }

    /** TVmaze show catalogue page (250 shows/page, ascending id). */
    fun tvMazeShows(page: Int = 1): List<TmdbItem> {
        val shows = JSONArray(getJson("https://api.tvmaze.com/shows?page=$page"))
        val items = ArrayList<TmdbItem>()
        for (i in 0 until shows.length()) {
            val show = shows.optJSONObject(i) ?: continue
            val tvMazeId = show.optInt("id", 0)
            val name = show.optString("name")
            if (tvMazeId <= 0 || name.isBlank()) continue
            val image = show.optJSONObject("image")
            val summary = show.optString("summary")
                .replace(Regex("<[^>]+>"), "")
                .replace("&nbsp;", " ")
                .trim()
            items.add(
                TmdbItem(
                    id = 1_500_000_000 + (tvMazeId % 100_000_000),
                    mediaType = "tv",
                    name = name,
                    overview = summary,
                    posterPath = image?.optString("original")
                        ?.ifBlank { image.optString("medium") },
                    voteAverage = show.optJSONObject("rating")
                        ?.optDouble("average", 0.0)?.toFloat() ?: 0f,
                    firstAirDate = show.optString("premiered").ifBlank { null }
                )
            )
        }
        return items
    }

    /** AniList anime catalogue (GraphQL, keyless read). Popular TV anime. */
    fun anilistAnime(page: Int = 1): List<TmdbItem> {
        // AniList GraphQL API - free, no key needed for public read data.
        // POST https://graphql.anilist.co with {query, variables}.
        val query = """
            query (${'$'}page: Int) {
              Page(page: ${'$'}page, perPage: 25) {
                media(type: ANIME, sort: POPULARITY_DESC, isAdult: false) {
                  id
                  title { romaji english }
                  description(asHtml: false)
                  averageScore
                  seasonYear
                  coverImage { extraLarge large }
                  format
                }
              }
            }
        """.trimIndent()
        val variables = JSONObject().put("page", page)
        val body = JSONObject().put("query", query).put("variables", variables)
        val request = Request.Builder()
            .url("https://graphql.anilist.co")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json")
            .post(okhttp3.RequestBody.create(
                "application/json; charset=utf-8".toMediaType(), body.toString()
            ))
            .build()
        return client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use emptyList()
            val root = JSONObject(response.body?.string().orEmpty())
            val media = root.optJSONObject("data")
                ?.optJSONObject("Page")
                ?.optJSONArray("media") ?: return@use emptyList()
            val items = ArrayList<TmdbItem>()
            for (i in 0 until media.length()) {
                val anime = media.optJSONObject(i) ?: continue
                val id = anime.optInt("id", 0)
                if (id <= 0) continue
                val title = anime.optJSONObject("title")?.let { t ->
                    t.optString("english").ifBlank { t.optString("romaji") }
                }.orEmpty()
                if (title.isBlank()) continue
                val year = anime.optInt("seasonYear", 0)
                val cover = anime.optJSONObject("coverImage")?.optString("large").orEmpty()
                val format = anime.optString("format")
                val mediaType = if (format.equals("TV", true) || format.equals("TV_SHORT", true)) "tv" else "movie"
                val desc = anime.optString("description")
                    .replace(Regex("<[^>]+>"), "").trim()
                items.add(
                    TmdbItem(
                        id = 1_700_000_000 + (id % 100_000_000),
                        mediaType = mediaType,
                        title = title,
                        overview = desc,
                        posterPath = cover,
                        voteAverage = (anime.optInt("averageScore", 0) / 10.0).toFloat(),
                        releaseDate = if (year > 0) "$year-01-01" else null
                    )
                )
            }
            items
        }
    }

    /** Jikan anime catalogue (REST). Returns anime shows with year info. */
    fun jikanAnime(page: Int = 1): List<TmdbItem> {
        // Jikan v4 REST API - keyless, no account needed for read access.
        // Endpoint: https://api.jikan.moe/v4/anime/popular
        // Response: { "data": [{mal_id, title, synopsis, images, score, year...}] }
        val url = "https://api.jikan.moe/v4/anime/popular" +
            "?page=$page&limit=25&order_by=popularity&sort=desc"
        val root = JSONObject(getJson(url))
        val data = root.optJSONArray("data") ?: return emptyList()
        val items = ArrayList<TmdbItem>()
        for (i in 0 until data.length()) {
            val anime = data.optJSONObject(i) ?: continue
            val id = anime.optInt("mal_id", 0)
            val title = anime.optString("title")
            val synopsis = anime.optString("synopsis")
            val year = anime.optInt("year", 0)
            val images = anime.optJSONObject("images")
            val imageUrl = images?.optJSONObject("jpg")?.optString("image_url")
            val score = anime.optDouble("score", 0.0)
            val mediaType = if (anime.optString("type").equals("TV", ignoreCase = true)) "tv" else "movie"
            items.add(
                TmdbItem(
                    id = 1_600_000_000 + id,
                    mediaType = mediaType,
                    title = title,
                    overview = synopsis,
                    posterPath = imageUrl,
                    voteAverage = score.toFloat(),
                    releaseDate = if (year > 0) "$year-01-01" else null
                )
            )
        }
        return items
    }

    /** Internet Archive (archive.org) - free public domain movies & TV (search by title). */
    fun archiveMovies(query: String = "movie", page: Int = 1): List<TmdbItem> {
        // Archive.org full-text search JSON API, keyless read.
        // Returns items with identifier + metadata we can render + play directly.
        val url = "https://archive.org/advancedsearch.php" +
            "?q=${java.net.URLEncoder.encode(query, "UTF-8")}" +
            "&fl[]=identifier&fl[]=title&fl[]=description&fl[]=year&fl[]=mediatype" +
            "&rows=25&page=$page&output=json"
        return client.newCall(
            Request.Builder().url(url).header("Accept", "application/json").build()
        ).execute().use { response ->
            if (!response.isSuccessful) return@use emptyList()
            val root = JSONObject(response.body?.string().orEmpty())
            val docs = root.optJSONObject("response")
                ?.optJSONArray("docs") ?: return@use emptyList()
            val items = ArrayList<TmdbItem>()
            val usedIds = HashSet<Int>()
            for (i in 0 until docs.length()) {
                val doc = docs.optJSONObject(i) ?: continue
                val identifier = doc.optString("identifier")
                val title = doc.optString("title")
                if (identifier.isBlank() || title.isBlank()) continue
                val year = doc.optInt("year", 0)
                val desc = doc.optString("description").ifBlank { "" }
                val mediaType = doc.optString("mediatype")
                // Hash into the 1.8e9 namespace. Never clamp to 0: all negative
                // hashes collapsed to the same id (1800000000), which crashed
                // LazyRow with "Key was already used". Probe on collisions.
                var candidate = 1_800_000_000 +
                    Math.floorMod(identifier.hashCode(), 90_000_000)
                while (!usedIds.add(candidate)) {
                    candidate = 1_800_000_000 +
                        ((candidate - 1_800_000_000 + 1) % 90_000_000)
                }
                // Archive item page URL -> video file discovered server-side via /download
                // so playback just needs the identifier; we store it as the url path.
                items.add(
                    TmdbItem(
                        id = candidate,
                        mediaType = mediaType.ifBlank { "movie" },
                        title = title,
                        overview = desc,
                        posterPath = "",
                        voteAverage = 0f,
                        releaseDate = if (year > 0) "$year-01-01" else null
                    )
                )
            }
            items
        }
    }
}
