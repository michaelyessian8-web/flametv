package com.flametv.ui.component

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalIndication
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalIndication
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.flametv.data.database.MediaItemEntity
import com.flametv.data.network.TorBoxClient
import com.flametv.ui.isCompactWidth
import com.flametv.ui.pagePadding
import com.flametv.ui.tvClickable
import com.flametv.ui.tvActivate
import com.flametv.ui.theme.FlameRed
import com.flametv.ui.theme.FocusYellow
import com.flametv.ui.theme.SurfaceDark
import com.flametv.ui.theme.SurfaceLight
import com.flametv.ui.theme.TextSecondary

@Composable
fun TvFocusCard(
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
    content: @Composable (focused: Boolean) -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .onFocusChanged { focused = it.isFocused }
            .graphicsLayer {
                val s = if (focused) 1.08f else 1f
                scaleX = s; scaleY = s
            }
            .background(SurfaceDark)
            // Border must come AFTER background: an opaque background drawn
            // later paints over the border and hides the white focus outline.
            .border(
                width = if (focused) 4.dp else 0.dp,
                color = if (focused) Color.White else Color.Transparent,
                shape = RoundedCornerShape(8.dp)
            )
            .tvClickable { onClick() },
        contentAlignment = Alignment.Center
    ) { content(focused) }
}

/**
 * Primary/secondary action with an unmistakable TV cursor: white 3dp border,
 * 4% scale on focus, press feedback on touch, and Center/Enter activation.
 * Use instead of a bare Material Button wherever the cursor must be obvious.
 */
@Composable
fun TvButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    containerColor: Color = Color(0xFF2A2A32),
    contentColor: Color = Color.White,
    height: Dp = 48.dp,
    fontSize: TextUnit = 14.sp,
    fontWeight: FontWeight = FontWeight.SemiBold,
    focusRequester: FocusRequester? = null
) {
    var focused by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier = modifier
            .height(height)
            .clip(shape)
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .onFocusChanged { focused = it.isFocused }
            .graphicsLayer {
                val s = if (focused) 1.04f else if (pressed) 0.98f else 1f
                scaleX = s; scaleY = s
            }
            .background(if (enabled) containerColor else Color(0xFF2A2A32).copy(alpha = 0.45f), shape)
            .border(
                width = if (focused) 3.dp else 1.dp,
                color = if (focused) Color.White else Color(0xFF555555),
                shape = shape
            )
            .then(
                if (enabled) Modifier
                    .focusable()
                    .clickable(
                        onClick = onClick,
                        indication = LocalIndication.current,
                        interactionSource = interaction
                    )
                    .onKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown &&
                            (event.key == Key.DirectionCenter || event.key == Key.Enter || event.key == Key.NumPadEnter)
                        ) {
                            onClick()
                            true
                        } else false
                    }
                else Modifier
            ),
        contentAlignment = Alignment.Center
    ) {
        Box(Modifier.padding(horizontal = 20.dp)) {
            Text(
                text = text,
                color = if (enabled) contentColor else contentColor.copy(alpha = 0.4f),
                fontSize = fontSize,
                fontWeight = fontWeight,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center
            )
        }
    }
}

/**
 * Focusable content row with the same clear cursor language as [TvButton]:
 * white border, accent background, subtle scale. Use for whole rows/cards
 * where the entire surface should be the click target (episode rows, source
 * candidates, TorBox items).
 */
@Composable
fun TvFocusRow(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    focusRequester: FocusRequester? = null,
    content: @Composable () -> Unit
) {
    var focused by remember { mutableStateOf(false) }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val shape = RoundedCornerShape(10.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
            .onFocusChanged { focused = it.isFocused }
            .graphicsLayer {
                val s = if (focused) 1.02f else if (pressed) 0.99f else 1f
                scaleX = s; scaleY = s
            }
            .background(if (focused) Color(0xFF2A2A38) else Color.Transparent, shape)
            .border(
                width = if (focused) 3.dp else 1.dp,
                color = if (focused) Color.White else Color(0xFF3A3A44),
                shape = shape
            )
            .then(
                if (enabled) Modifier
                    .focusable()
                    .clickable(
                        onClick = onClick,
                        indication = LocalIndication.current,
                        interactionSource = interaction
                    )
                    .onKeyEvent { event ->
                        if (event.type == KeyEventType.KeyDown &&
                            (event.key == Key.DirectionCenter || event.key == Key.Enter || event.key == Key.NumPadEnter)
                        ) {
                            onClick()
                            true
                        } else false
                    }
                else Modifier
            ),
        contentAlignment = Alignment.CenterStart
    ) {
        content()
    }
}

/** Requests focus on [requester] once the screen/entry is composed. */
@Composable
fun FocusOnEntry(requester: FocusRequester, delayMs: Long = 150L) {
    LaunchedEffect(requester) {
        kotlinx.coroutines.delay(delayMs)
        runCatching { requester.requestFocus() }
    }
}

/** 16:9 backdrop card used in horizontal carousels, with optional watch-progress bar. */
@Composable
fun MediaCard(
    item: MediaItemEntity,
    modifier: Modifier = Modifier,
    titleOverride: String? = null,
    subtitleOverride: String? = null,
    torboxAvailable: Boolean = false,
    onClick: () -> Unit
) {
    val imageUrl = item.backdropUrl.ifBlank { item.episodeStillUrl }.ifBlank { item.posterUrl }
    val cardWidth = if (isCompactWidth()) 240.dp else 300.dp
    Column(modifier = modifier.width(cardWidth)) {
        TvFocusCard(modifier = Modifier.height(cardWidth * 0.5625f).fillMaxWidth(), onClick = onClick) { focused ->
            Box(Modifier.fillMaxSize()) {
                if (imageUrl.isNotBlank()) {
                    AsyncImage(
                        model = imageUrl,
                        contentDescription = item.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(SurfaceLight, SurfaceDark))))
                    Text(
                        text = item.title.take(2).uppercase(),
                        color = FlameRed, fontSize = 42.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.Center)
                    )
                }
                if (item.progressFraction > 0f) {
                    Box(
                        Modifier.align(Alignment.BottomStart).fillMaxWidth()
                            .height(5.dp).background(Color.Black.copy(alpha = 0.6f))
                    ) {
                        Box(
                            Modifier.fillMaxWidth(item.progressFraction).height(5.dp)
                                .background(FlameRed)
                        )
                    }
                }
                if (focused) {
                    Box(
                        Modifier.align(Alignment.Center).size(56.dp)
                            .clip(RoundedCornerShape(28.dp)).background(FlameRed),
                        contentAlignment = Alignment.Center
                    ) { Text("▶", color = Color.White, fontSize = 22.sp) }
                }
                if (torboxAvailable) {
                    Text(
                        "☁ TorBox",
                        color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.TopEnd)
                            .padding(6.dp)
                            .background(Color(0xFF4CAF50), RoundedCornerShape(4.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        }
        Text(
            text = titleOverride ?: item.episodeTitle.ifBlank { item.title },
            color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 8.dp, start = 4.dp)
        )
        Text(
            text = subtitleOverride ?: buildString {
                if (item.isTv) append("S${item.season ?: 0} E${item.episode ?: 0}  ")
                if (item.year != null) append(item.year)
                if (item.rating > 0f) append("  ★ %.1f".format(item.rating))
            },
            color = TextSecondary, fontSize = 12.sp, maxLines = 1,
            modifier = Modifier.padding(start = 4.dp)
        )
    }
}

/** 2:3 poster card used for Movies / TV Shows libraries. */
@Composable
fun PosterCard(
    item: MediaItemEntity,
    modifier: Modifier = Modifier,
    width: Dp = 160.dp,
    torboxAvailable: Boolean = false,
    onClick: () -> Unit
) {
    Column(modifier = modifier.width(width)) {
        TvFocusCard(modifier = Modifier.height(width * 1.5f).fillMaxWidth(), onClick = onClick) { _ ->
            Box(Modifier.fillMaxSize()) {
                val imageUrl = item.posterUrl.ifBlank { item.backdropUrl }
                if (imageUrl.isNotBlank()) {
                    AsyncImage(
                        model = imageUrl,
                        contentDescription = item.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Box(Modifier.fillMaxSize().background(Brush.linearGradient(listOf(SurfaceLight, SurfaceDark))))
                    Text(
                        text = item.title,
                        color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.Center).padding(10.dp)
                    )
                }
                if (item.incomplete) {
                    Text(
                        "▼ ${(item.downloadPercent * 100).toInt()}%",
                        color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.TopStart)
                            .padding(6.dp)
                            .background(Color(0xFFE50914), RoundedCornerShape(4.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
                if (torboxAvailable) {
                    Text(
                        "☁ TorBox",
                        color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                        modifier = Modifier.align(Alignment.TopEnd)
                            .padding(6.dp)
                            .background(Color(0xFF4CAF50), RoundedCornerShape(4.dp))
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                    )
                }
            }
        }
        Text(
            text = item.title, color = Color.White, fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp, start = 2.dp)
        )
        Text(
            text = buildString {
                if (item.year != null) append(item.year)
                if (item.rating > 0f) append("  ★ %.1f".format(item.rating))
            },
            color = TextSecondary, fontSize = 12.sp,
            modifier = Modifier.padding(start = 2.dp)
        )
    }
}

@Composable
fun SectionTitle(text: String) {
    Text(
        text = text,
        color = Color.White,
        fontSize = 20.sp,
        fontWeight = FontWeight.Bold,
        modifier = Modifier.padding(start = pagePadding(), top = 24.dp, bottom = 12.dp)
    )
}

/** A single selectable item in a [TvDropdownMenu]. */
data class TvDropdownItem(
    val label: String,
    val badge: String = "",
    val onClick: () -> Unit
)

/**
 * D-pad navigable dropdown overlay for TV remotes.
 *
 * Material3 [DropdownMenu][androidx.compose.material3.DropdownMenu] does not
 * deliver D-pad Up/Down to its items on Android TV, so once opened the audio
 * track and source pickers were unreachable by remote. This replaces them:
 * a single focusable box handles DirectionUp/Down (moves the highlight),
 * DirectionCenter/Enter (selects the highlighted item) and Back (dismisses).
 * Items are also touch-friendly.
 *
 * @param expanded whether the menu is shown
 * @param onDismissRequest called to close the menu
 * @param items the selectable items
 * @param selectedIndex the currently-active item (drawn with the accent color)
 * @param modifier positioning/sizing (e.g. align + padding relative to the anchor)
 */
@Composable
fun TvDropdownMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    items: List<TvDropdownItem>,
    selectedIndex: Int = -1,
    modifier: Modifier = Modifier,
) {
    if (!expanded || items.isEmpty()) return

    var focusIndex by remember { mutableIntStateOf(0) }
    val menuFocus = remember { FocusRequester() }

    // Focus the menu when it opens so D-pad navigation works immediately.
    LaunchedEffect(expanded) {
        if (expanded) {
            kotlinx.coroutines.delay(60)
            runCatching { menuFocus.requestFocus() }
        }
    }

    Box(
        modifier = modifier
            .background(Color(0xFF16161C), RoundedCornerShape(8.dp))
            .padding(4.dp)
            .focusable()
            .focusRequester(menuFocus)
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                when (event.key) {
                    Key.DirectionUp -> {
                        focusIndex = (focusIndex - 1).coerceAtLeast(0)
                        true
                    }
                    Key.DirectionDown -> {
                        focusIndex = (focusIndex + 1).coerceAtMost(items.lastIndex)
                        true
                    }
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        items[focusIndex].onClick()
                        onDismissRequest()
                        true
                    }
                    Key.Back -> {
                        onDismissRequest()
                        true
                    }
                    else -> false
                }
            },
    ) {
        Column(Modifier.fillMaxWidth()) {
            items.forEachIndexed { idx, item ->
                val isCurrent = idx == selectedIndex
                val isFocused = idx == focusIndex
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 7.dp, horizontal = 10.dp)
                        .background(
                            if (isFocused || isCurrent) Color(0xFFD32F2F) else Color.Transparent,
                            RoundedCornerShape(6.dp)
                        )
                        .clickable { item.onClick(); onDismissRequest() },
                ) {
                    Column(horizontalAlignment = Alignment.Start) {
                        Text(
                            text = item.label,
                            color = Color.White,
                            fontSize = 14.sp,
                            maxLines = 2
                        )
                        if (item.badge.isNotBlank()) {
                            Text(
                                text = item.badge,
                                color = Color(0xFFA8A8B5),
                                fontSize = 11.sp,
                                maxLines = 1
                            )
                        }
                    }
                }
            }
        }
    }
}
