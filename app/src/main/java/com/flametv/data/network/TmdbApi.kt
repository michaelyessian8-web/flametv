package com.flametv.data.network

import com.google.gson.annotations.SerializedName
import com.flametv.server.AppNet
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import retrofit2.http.GET
import retrofit2.http.Path
import retrofit2.http.Query
import java.util.concurrent.TimeUnit

/** Free TMDB REST API (https://www.themoviedb.org). Key is user-supplied, stored in DataStore. */
interface TmdbApi {
    @GET("search/movie")
    suspend fun searchMovies(
        @Query("api_key") apiKey: String,
        @Query("query") query: String,
        @Query("year") year: Int? = null,
        @Query("include_adult") includeAdult: Boolean = false,
        @Query("language") language: String = "en-US"
    ): TmdbSearchResponse

    @GET("search/tv")
    suspend fun searchTv(
        @Query("api_key") apiKey: String,
        @Query("query") query: String,
        @Query("include_adult") includeAdult: Boolean = false,
        @Query("language") language: String = "en-US"
    ): TmdbSearchResponse

    @GET("movie/{id}")
    suspend fun getMovie(
        @Query("api_key") apiKey: String,
        @Path("id") id: Int,
        @Query("language") language: String = "en-US"
    ): TmdbItem

    @GET("tv/{id}")
    suspend fun getTv(
        @Query("api_key") apiKey: String,
        @Path("id") id: Int,
        @Query("language") language: String = "en-US"
    ): TmdbItem

    /** IMDb id lookup (for torrent-addon fallbacks that only accept tt ids). */
    @GET("movie/{id}/external_ids")
    suspend fun getMovieExternalIds(
        @Query("api_key") apiKey: String,
        @Path("id") id: Int
    ): TmdbExternalIds

    @GET("tv/{id}/external_ids")
    suspend fun getTvExternalIds(
        @Query("api_key") apiKey: String,
        @Path("id") id: Int
    ): TmdbExternalIds

    @GET("tv/{id}/season/{season_number}")
    suspend fun getSeason(
        @Query("api_key") apiKey: String,
        @Path("id") id: Int,
        @Path("season_number") season: Int,
        @Query("language") language: String = "en-US"
    ): TmdbSeason

    // ---- Discover rows (browse TMDB titles that are NOT in the library yet) ----
    @GET("trending/movie/week")
    suspend fun trendingMovies(
        @Query("api_key") apiKey: String,
        @Query("page") page: Int = 1,
        @Query("language") language: String = "en-US"
    ): TmdbSearchResponse

    @GET("trending/tv/week")
    suspend fun trendingTv(
        @Query("api_key") apiKey: String,
        @Query("page") page: Int = 1,
        @Query("language") language: String = "en-US"
    ): TmdbSearchResponse

    @GET("movie/popular")
    suspend fun popularMovies(
        @Query("api_key") apiKey: String,
        @Query("page") page: Int = 1,
        @Query("language") language: String = "en-US"
    ): TmdbSearchResponse

    @GET("tv/popular")
    suspend fun popularTv(
        @Query("api_key") apiKey: String,
        @Query("page") page: Int = 1,
        @Query("language") language: String = "en-US"
    ): TmdbSearchResponse

    @GET("search/multi")
    suspend fun searchMulti(
        @Query("api_key") apiKey: String,
        @Query("query") query: String,
        @Query("include_adult") includeAdult: Boolean = false,
        @Query("language") language: String = "en-US"
    ): TmdbSearchResponse

    // ---- Full-catalog browsing (paginated, up to TMDB's page limit) --------
    @GET("discover/movie")
    suspend fun discoverMovies(
        @Query("api_key") apiKey: String,
        @Query("sort_by") sortBy: String = "popularity.desc",
        @Query("page") page: Int = 1,
        @Query("vote_count.gte") voteCountGte: Int = 50,
        @Query("with_watch_providers") withWatchProviders: String? = null,
        @Query("watch_region") watchRegion: String? = null,
        @Query("include_adult") includeAdult: Boolean = false,
        @Query("language") language: String = "en-US"
    ): TmdbSearchResponse

    @GET("discover/tv")
    suspend fun discoverTv(
        @Query("api_key") apiKey: String,
        @Query("sort_by") sortBy: String = "popularity.desc",
        @Query("page") page: Int = 1,
        @Query("vote_count.gte") voteCountGte: Int = 50,
        @Query("with_watch_providers") withWatchProviders: String? = null,
        @Query("watch_region") watchRegion: String? = null,
        @Query("language") language: String = "en-US"
    ): TmdbSearchResponse
}

data class TmdbExternalIds(
    @SerializedName("imdb_id") val imdbId: String? = null
)

data class TmdbSearchResponse(
    val page: Int = 1,
    @SerializedName("total_results") val totalResults: Int = 0,
    val results: List<TmdbItem> = emptyList()
)

data class TmdbItem(
    val id: Int = 0,
    @SerializedName("media_type") val mediaType: String = "",
    val title: String? = null,
    val name: String? = null,
    @SerializedName("original_title") val originalTitle: String? = null,
    @SerializedName("original_name") val originalName: String? = null,
    val overview: String = "",
    @SerializedName("poster_path") val posterPath: String? = null,
    @SerializedName("backdrop_path") val backdropPath: String? = null,
    @SerializedName("vote_average") val voteAverage: Float = 0f,
    @SerializedName("release_date") val releaseDate: String? = null,
    @SerializedName("first_air_date") val firstAirDate: String? = null,
    val seasons: List<TmdbSeason> = emptyList()
) {
    val displayTitle: String get() = title ?: name ?: originalTitle ?: originalName ?: ""
    fun posterUrl(size: String = "w500"): String = when {
        posterPath.isNullOrBlank() -> ""
        // Keyless providers (YTS/TVMaze) supply absolute poster URLs.
        posterPath.startsWith("http://") || posterPath.startsWith("https://") -> posterPath
        else -> "https://image.tmdb.org/t/p/$size$posterPath"
    }
    fun backdropUrl(size: String = "w1280"): String = when {
        backdropPath.isNullOrBlank() -> ""
        backdropPath.startsWith("http://") || backdropPath.startsWith("https://") -> backdropPath
        else -> "https://image.tmdb.org/t/p/$size$backdropPath"
    }
}

data class TmdbSeason(
    val id: Int = 0,
    val name: String = "",
    @SerializedName("season_number") val seasonNumber: Int = 0,
    val episodes: List<TmdbEpisode> = emptyList()
)

data class TmdbEpisode(
    val id: Int = 0,
    val name: String = "",
    @SerializedName("episode_number") val episodeNumber: Int = 0,
    @SerializedName("season_number") val seasonNumber: Int = 0,
    val overview: String = "",
    @SerializedName("still_path") val stillPath: String? = null,
    @SerializedName("vote_average") val voteAverage: Float = 0f
) {
    fun stillUrl(size: String = "w500"): String =
        stillPath?.let { "https://image.tmdb.org/t/p/$size$it" } ?: ""
}

object TmdbClient {
    private val okHttp = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .proxySelector(AppNet.proxySelector)
        .build()

    val api: TmdbApi by lazy {
        Retrofit.Builder()
            .baseUrl("https://api.themoviedb.org/3/")
            .client(okHttp)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(TmdbApi::class.java)
    }
}
