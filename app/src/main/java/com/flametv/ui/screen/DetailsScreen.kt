package com.flametv.ui.screen

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import coil.compose.AsyncImage
import com.flametv.data.database.MediaItemEntity
import com.flametv.data.network.TmdbEpisode
import com.flametv.data.network.TmdbItem
import com.flametv.ui.LibraryViewModel
import com.flametv.ui.continueEpisodeForShow
import com.flametv.ui.episodesForShow
import com.flametv.ui.formatWatchTime
import com.flametv.ui.isCompactWidth
import com.flametv.ui.pagePadding
import com.flametv.ui.tvActivate
import com.flametv.ui.tvClickable
import com.flametv.ui.theme.BackgroundBlack
import com.flametv.ui.theme.FlameRed
import com.flametv.ui.theme.SurfaceDark
import com.flametv.ui.theme.TextSecondary

@Composable
fun DetailsScreen(
    viewModel: LibraryViewModel,
    startItemId: Int,
    /** (item, startFromBeginning) - false resumes an in-progress item at its last position. */
    onPlay: (MediaItemEntity, Boolean) -> Unit,
    onBack: () -> Unit = {}
) {
    val all by viewModel.allItems.collectAsState()
    val start = all.firstOrNull { it.id == startItemId }
    if (start == null) {
        Box(Modifier.fillMaxSize().background(BackgroundBlack), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Title not found.", color = Color.White, fontSize = 18.sp)
                Spacer(Modifier.height(12.dp))
                Button(onClick = onBack) { Text("Back") }
            }
        }
        return
    }

    // Incomplete (still downloading) titles stream in place from the host
    // download instead of opening the regular player route.
    val playHandler: (MediaItemEntity, Boolean) -> Unit = { ep, restart ->
        if (ep.incomplete) viewModel.streamLibraryTitle(ep) else onPlay(ep, restart)
    }

    if (!start.isTv) {
        MovieDetails(item = start, viewModel = viewModel, onPlay = { restart -> playHandler(start, restart) })
    } else {
        TvShowDetails(viewModel = viewModel, start = start, onPlay = playHandler)
    }
}

@Composable
private fun MovieDetails(item: MediaItemEntity, viewModel: LibraryViewModel, onPlay: (Boolean) -> Unit) {
    val pagePad = pagePadding()
    val overviewEndPad = if (isCompactWidth()) pagePad else 200.dp
    val textFraction = if (isCompactWidth()) 0.95f else 0.65f
    Column(Modifier.fillMaxSize().background(BackgroundBlack)) {
        Box(Modifier.fillMaxWidth().height(430.dp)) {
            val backdrop = item.backdropUrl.ifBlank { item.posterUrl }
            if (backdrop.isNotBlank()) {
                AsyncImage(backdrop, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            }
            Box(
                Modifier.fillMaxSize().background(
                    Brush.horizontalGradient(
                        listOf(Color.Black.copy(alpha = 0.85f), Color.Black.copy(alpha = 0.3f), Color.Transparent)
                    )
                )
            )
            Column(Modifier.align(Alignment.BottomStart).padding(start = pagePad, bottom = 32.dp).fillMaxWidth(textFraction)) {
                Text(item.title, color = Color.White, fontSize = 42.sp, fontWeight = FontWeight.Bold)
                val meta = buildString {
                    item.year?.let { append("$it  ") }
                    if (item.rating > 0f) append("★ %.1f".format(item.rating))
                }
                if (meta.isNotBlank()) Text(meta, color = TextSecondary, fontSize = 15.sp, modifier = Modifier.padding(top = 8.dp))
                Row(
                    Modifier.padding(top = 18.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Button(
                        onClick = { onPlay(false) }, shape = RoundedCornerShape(6),
                        colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                        modifier = Modifier.height(48.dp).tvActivate { onPlay(false) }
                    ) {
                        Text(
                            when {
                                item.incomplete ->
                                    "▶  Stream now · ${(item.downloadPercent * 100).toInt()}% downloaded"
                                item.isInProgress && item.durationMs > 0 ->
                                    "▶  Resume · ${formatWatchTime(item.durationMs - item.positionMs)} left"
                                item.isInProgress -> "▶  Resume · ${formatWatchTime(item.positionMs)}"
                                else -> "▶  Play"
                            },
                            fontSize = 17.sp, fontWeight = FontWeight.Bold
                        )
                    }
                    if (item.isInProgress || item.isFinished) {
                        Button(
                            onClick = { onPlay(true) }, shape = RoundedCornerShape(6),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = Color(0xFF6D6D6E).copy(alpha = 0.7f),
                                contentColor = Color.White
                            ),
                            modifier = Modifier.height(48.dp).tvActivate { onPlay(true) }
                        ) { Text("↺  Restart", fontSize = 17.sp, fontWeight = FontWeight.Bold) }
                    }
                    Button(
                        onClick = {
                            viewModel.resolveAndStreamInternet(
                                com.flametv.data.network.TmdbItem(
                                    id = item.tmdbId ?: 0,
                                    mediaType = "movie",
                                    title = item.title,
                                    overview = item.overview,
                                    posterPath = item.posterUrl.ifBlank { null },
                                    backdropPath = item.backdropUrl.ifBlank { null },
                                    voteAverage = item.rating,
                                    releaseDate = item.year?.toString()
                                ), "movie"
                            )
                        },
                        shape = RoundedCornerShape(6),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Color(0xFF2196F3),
                            contentColor = Color.White
                        ),
                        modifier = Modifier.height(48.dp).tvActivate {
                            viewModel.resolveAndStreamInternet(
                                com.flametv.data.network.TmdbItem(
                                    id = item.tmdbId ?: 0,
                                    mediaType = "movie",
                                    title = item.title,
                                    overview = item.overview,
                                    posterPath = item.posterUrl.ifBlank { null },
                                    backdropPath = item.backdropUrl.ifBlank { null },
                                    voteAverage = item.rating,
                                    releaseDate = item.year?.toString()
                                ), "movie"
                            )
                        }
                    ) { Text("🌐  Stream", fontSize = 17.sp, fontWeight = FontWeight.Bold) }
                }
            }
        }
        Text(
            item.overview.ifBlank { "No synopsis available. Add a TMDB API key in Server Setup to fetch artwork and descriptions." },
            color = Color(0xFFE5E5E5), fontSize = 16.sp, lineHeight = 24.sp,
            modifier = Modifier.padding(start = pagePad, end = overviewEndPad, top = 24.dp)
        )
    }
}

private sealed interface ShowEpisode {
    data class Library(val item: MediaItemEntity) : ShowEpisode
    data class Remote(val episode: TmdbEpisode) : ShowEpisode
}

@Composable
private fun TvShowDetails(
    viewModel: LibraryViewModel,
    start: MediaItemEntity,
    onPlay: (MediaItemEntity, Boolean) -> Unit
) {
    val all by viewModel.allItems.collectAsState()
    val episodes = remember(all, start.id) { episodesForShow(all, start) }
    val tmdbEpisodes by viewModel.libraryShowEpisodes.collectAsState()
    val tmdbEpisodesLoading by viewModel.libraryShowEpisodesLoading.collectAsState()
    LaunchedEffect(start.id) {
        viewModel.loadLibraryShowEpisodes(start.tmdbId, start.title, episodes)
    }
    val seasons = remember(tmdbEpisodes, episodes) {
        (tmdbEpisodes.map { it.seasonNumber } + episodes.map { it.season ?: 1 })
            .filter { it > 0 }.distinct().sorted()
    }
    var selectedSeason by remember(start.id) { mutableIntStateOf(start.season ?: 1) }
    LaunchedEffect(seasons) {
        if (seasons.isNotEmpty() && selectedSeason !in seasons) {
            selectedSeason = start.season?.takeIf { it in seasons } ?: seasons.first()
        }
    }
    // Build the Discover-shaped TMDB item for streaming episodes that are not
    // in the library folder; resolution uses the same id/title/imdb path.
    val showItem = remember(
        start.tmdbId, start.title, start.overview, start.posterUrl,
        start.backdropUrl, start.rating, start.year
    ) {
        TmdbItem(
            id = start.tmdbId ?: 0,
            mediaType = "tv",
            name = start.title,
            overview = start.overview,
            posterPath = start.posterUrl.ifBlank { null },
            backdropPath = start.backdropUrl.ifBlank { null },
            voteAverage = start.rating,
            releaseDate = start.year?.toString(),
            firstAirDate = start.year?.toString()
        )
    }
    // All episodes of the selected season: library rows as before, plus
    // missing ones from TMDB that stream via the same resolver as Discover.
    val seasonEpisodes: List<ShowEpisode> = remember(selectedSeason, tmdbEpisodes, episodes) {
        val tmdbSeason = tmdbEpisodes.filter { it.seasonNumber == selectedSeason }
            .sortedBy { it.episodeNumber }
        val librarySeason = episodes.filter { (it.season ?: 1) == selectedSeason }
            .sortedBy { it.episode ?: 0 }
        val libraryByNumber = librarySeason.associateBy { it.episode ?: 0 }
        val tmdbNumbers = tmdbSeason.map { it.episodeNumber }.toSet()
        val merged = buildList {
            tmdbSeason.forEach { ep ->
                val lib = libraryByNumber[ep.episodeNumber]
                add(if (lib != null) ShowEpisode.Library(lib) else ShowEpisode.Remote(ep))
            }
            librarySeason.forEach { lib ->
                if ((lib.episode ?: 0) !in tmdbNumbers) add(ShowEpisode.Library(lib))
            }
        }
        merged.sortedWith(
            compareBy<ShowEpisode> {
                when (it) {
                    is ShowEpisode.Library -> it.item.episode ?: 0
                    is ShowEpisode.Remote -> it.episode.episodeNumber
                }
            }
        )
    }
    // Main button target: resume the in-progress episode, else the next
    // unfinished one, else episode 1 (replay). Never a finished episode
    // resumed into its closing seconds.
    // When no episodes can be selected (empty list), fall back to the show
    // representative (groupedShows already picks the first episode, i.e. S1E1)
    // and force season/episode to 1 so the stream starts at S1E1.
    val continueTarget = remember(episodes) {
        continueEpisodeForShow(episodes)
            ?: start.copy(season = start.season ?: 1, episode = start.episode ?: 1)
    }
    val resumeEpisode = episodes.filter { it.isInProgress }.maxByOrNull { it.lastPlayedAt }
    val pagePad = pagePadding()
    val textFraction = if (isCompactWidth()) 0.95f else 0.65f

    LazyColumn(
        Modifier.fillMaxSize().background(BackgroundBlack),
        contentPadding = PaddingValues(bottom = 48.dp)
    ) {
        item {
            Box(Modifier.fillMaxWidth().height(400.dp)) {
                val backdrop = start.backdropUrl.ifBlank { start.posterUrl }
                if (backdrop.isNotBlank()) {
                    AsyncImage(backdrop, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                }
                Box(
                    Modifier.fillMaxSize().background(
                        Brush.horizontalGradient(
                            listOf(Color.Black.copy(alpha = 0.85f), Color.Black.copy(alpha = 0.3f), Color.Transparent)
                        )
                    )
                )
                Column(Modifier.align(Alignment.BottomStart).padding(start = pagePad, bottom = 30.dp).fillMaxWidth(textFraction)) {
                    Text(start.title, color = Color.White, fontSize = 42.sp, fontWeight = FontWeight.Bold)
                    val meta = buildString {
                        start.year?.let { append("$it  ") }
                        if (start.rating > 0f) append("★ %.1f  ".format(start.rating))
                        append("TV Series")
                    }
                    Text(meta, color = TextSecondary, fontSize = 15.sp, modifier = Modifier.padding(top = 8.dp))
                    Text(
                        start.overview, color = Color(0xFFE5E5E5), fontSize = 15.sp, maxLines = 3,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp)
                    )
                    Row(
                        Modifier.padding(top = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Button(
                            onClick = { onPlay(continueTarget, false) }, shape = RoundedCornerShape(6),
                            colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                            modifier = Modifier.height(48.dp)
                                .tvActivate { onPlay(continueTarget, false) }
                        ) {
                            Text(
                                when {
                                    continueTarget.incomplete ->
                                        "▶  Stream S${continueTarget.season ?: 1}E${continueTarget.episode ?: 1}" +
                                            " · ${(continueTarget.downloadPercent * 100).toInt()}% downloaded"
                                    resumeEpisode != null && resumeEpisode.id == continueTarget.id &&
                                        resumeEpisode.durationMs > 0 ->
                                        "▶  Resume S${continueTarget.season ?: 1}E${continueTarget.episode ?: 1}" +
                                            " · ${formatWatchTime(resumeEpisode.durationMs - resumeEpisode.positionMs)} left"
                                    resumeEpisode != null && resumeEpisode.id == continueTarget.id ->
                                        "▶  Resume S${continueTarget.season ?: 1}E${continueTarget.episode ?: 1}" +
                                            " · ${formatWatchTime(resumeEpisode.positionMs)}"
                                    episodes.all { it.isFinished } -> "▶  Play Again"
                                    else -> "▶  Play S${continueTarget.season ?: 1}E${continueTarget.episode ?: 1}"
                                },
                                fontSize = 17.sp, fontWeight = FontWeight.Bold
                            )
                        }
                        if (continueTarget.isInProgress || continueTarget.isFinished) {
                            Button(
                                onClick = { onPlay(continueTarget, true) }, shape = RoundedCornerShape(6),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Color(0xFF6D6D6E).copy(alpha = 0.7f),
                                    contentColor = Color.White
                                ),
                                modifier = Modifier.height(48.dp)
                                    .tvActivate { onPlay(continueTarget, true) }
                            ) { Text("↺  Restart", fontSize = 17.sp, fontWeight = FontWeight.Bold) }
                        }
                    }
                }
            }
        }

        item {
            Text(
                "Episodes", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = pagePad, top = 28.dp, bottom = 10.dp)
            )
        }
        item {
            LazyRow(
                contentPadding = PaddingValues(horizontal = pagePad),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(seasons, key = { "season-$it" }) { season ->
                    SeasonChip(
                        label = "Season $season",
                        selected = season == selectedSeason,
                        onClick = { selectedSeason = season }
                    )
                }
            }
        }

        if (tmdbEpisodesLoading && tmdbEpisodes.isEmpty()) {
            item {
                Text(
                    "Loading full episode list…",
                    color = TextSecondary, fontSize = 14.sp,
                    modifier = Modifier.padding(start = pagePad, bottom = 8.dp)
                )
            }
        }
        items(seasonEpisodes, key = { ep ->
            when (ep) {
                is ShowEpisode.Library -> "ep-${ep.item.id}"
                is ShowEpisode.Remote ->
                    "remote-${ep.episode.seasonNumber}-${ep.episode.episodeNumber}"
            }
        }) { ep ->
            when (ep) {
                is ShowEpisode.Library ->
                    EpisodeRow(episode = ep.item, onPlay = { onPlay(ep.item, false) })
                is ShowEpisode.Remote -> MissingEpisodeRow(
                    episode = ep.episode,
                    onStream = {
                        viewModel.resolveAndStreamInternet(
                            showItem, "tv", ep.episode.seasonNumber, ep.episode.episodeNumber
                        )
                    }
                )
            }
        }
    }
}

@Composable
private fun SeasonChip(label: String, selected: Boolean, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(
        Modifier.clip(RoundedCornerShape(20.dp))
            .background(if (selected) FlameRed else SurfaceDark)
            .border(2.dp, if (focused) Color.White else Color.Transparent, RoundedCornerShape(20.dp))
            .onFocusChanged { focused = it.isFocused }
            .tvClickable { onClick() }
            .padding(horizontal = 20.dp, vertical = 10.dp)
    ) {
        Text(label, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun EpisodeRow(episode: MediaItemEntity, onPlay: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = pagePadding(), vertical = 6.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (focused) SurfaceDark.copy(alpha = 0.9f) else Color.Transparent)
            .border(2.dp, if (focused) Color.White else Color.Transparent, RoundedCornerShape(8.dp))
            .onFocusChanged { focused = it.isFocused }
            .tvClickable { onPlay() }
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            "${episode.episode ?: 0}", color = Color.White, fontSize = 24.sp,
            fontWeight = FontWeight.Bold, modifier = Modifier.width(48.dp)
        )
        Box(Modifier.size(width = 200.dp, height = 112.dp).clip(RoundedCornerShape(6.dp)).background(SurfaceDark)) {
            val still = episode.episodeStillUrl.ifBlank { episode.backdropUrl }
            if (still.isNotBlank()) {
                AsyncImage(still, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else if (focused) {
                Text("▶", color = Color.White, fontSize = 26.sp, modifier = Modifier.align(Alignment.Center))
            }
            if (episode.progressFraction > 0f) {
                Box(
                    Modifier.align(Alignment.BottomStart).fillMaxWidth().height(4.dp)
                        .background(Color.Black.copy(alpha = 0.6f))
                ) {
                    Box(Modifier.fillMaxWidth(episode.progressFraction).height(4.dp).background(FlameRed))
                }
            }
        }
        Column(Modifier.padding(start = 20.dp).weight(1f)) {
            Text(
                episode.episodeTitle.ifBlank { "Episode ${episode.episode ?: 0}" },
                color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1
            )
            Text(
                episode.episodeOverview.ifBlank { episode.overview },
                color = TextSecondary, fontSize = 14.sp, maxLines = 2,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp)
            )
            when {
                episode.isInProgress && episode.durationMs > 0 -> Text(
                    "Resume · ${formatWatchTime(episode.durationMs - episode.positionMs)} left",
                    color = FlameRed, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 4.dp)
                )
                episode.isInProgress -> Text(
                    "Resume · ${formatWatchTime(episode.positionMs)} in",
                    color = FlameRed, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(top = 4.dp)
                )
                episode.isFinished -> Text(
                    "Watched · tap to play again from the start",
                    color = TextSecondary, fontSize = 13.sp,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
        if (focused) {
            Text("▶  Play", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 16.dp))
        }
    }
}

/** An episode the library folder does not contain: tappable to stream it
 *  through the same host resolver Discover uses. */
@Composable
private fun MissingEpisodeRow(
    episode: TmdbEpisode,
    onStream: () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = pagePadding(), vertical = 6.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (focused) SurfaceDark.copy(alpha = 0.9f) else Color(0xFF1A1A1F))
            .border(2.dp, if (focused) Color.White else Color.Transparent, RoundedCornerShape(8.dp))
            .onFocusChanged { focused = it.isFocused }
            .tvClickable { onStream() }
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            "${episode.episodeNumber}", color = Color(0xFFB3B3B3), fontSize = 24.sp,
            fontWeight = FontWeight.Bold, modifier = Modifier.width(48.dp)
        )
        Box(Modifier.size(width = 200.dp, height = 112.dp).clip(RoundedCornerShape(6.dp)).background(SurfaceDark)) {
            val still = episode.stillUrl()
            if (still.isNotBlank()) {
                AsyncImage(still, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else if (focused) {
                Text("∞", color = Color.White, fontSize = 28.sp, modifier = Modifier.align(Alignment.Center))
            }
            Text(
                "NOT IN LIBRARY", color = Color(0xFFFFB74D), fontSize = 10.sp,
                fontWeight = FontWeight.Bold, modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp)
            )
        }
        Column(Modifier.padding(start = 20.dp).weight(1f)) {
            Text(
                episode.name.ifBlank { "Episode ${episode.episodeNumber}" },
                color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1
            )
            Text(
                episode.overview.ifBlank { "Not in the library folder - stream it from the host." },
                color = TextSecondary, fontSize = 14.sp, maxLines = 2,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp)
            )
            Text(
                "∞  Stream · same as Discover", color = Color(0xFFFF8A65), fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 4.dp)
            )
        }
        if (focused) {
            Text("∞  Stream", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 16.dp))
        }
    }
}
