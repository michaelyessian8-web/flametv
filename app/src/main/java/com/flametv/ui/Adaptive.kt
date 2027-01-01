package com.flametv.ui

import android.content.res.Configuration
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Screen adaptation shared by all screens.
 *
 * The same UI runs on an Android TV box (leanback, landscape, D-pad) and on a
 * phone (portrait/landscape, touch). TV / large window -> roomy TV layout with a
 * side rail; compact phone window -> phone layout with tighter padding and a
 * bottom navigation bar. Orientation itself is unrestricted in the manifest, so
 * rotating a phone recomposes everything through these helpers automatically.
 */
@Composable
fun isTvOrLargeScreen(): Boolean {
    val config = LocalConfiguration.current
    val isTv = (config.uiMode and Configuration.UI_MODE_TYPE_MASK) == Configuration.UI_MODE_TYPE_TELEVISION
    return isTv || config.screenWidthDp >= 600
}

/** True on a compact (phone portrait) window. */
@Composable
fun isCompactWidth(): Boolean = !isTvOrLargeScreen()

/** Standard horizontal page padding: 48dp on TV/large, 16dp on phones. */
@Composable
fun pagePadding() = if (isTvOrLargeScreen()) 48.dp else 16.dp

/**
 * Modifier.clickable that also reacts to the TV remote's Center button.
 *
 * Plain `clickable` relies on key handling that some Android TV remotes never
 * deliver for DirectionCenter (focus moves but nothing activates). Handling
 * Center/Enter explicitly - exactly like the player does - makes every card,
 * row, chip and button work with the D-pad. Works for touch too (clickable).
 */
fun Modifier.tvClickable(onClick: () -> Unit): Modifier =
    this.focusable()
        .clickable { onClick() }
        .onKeyEvent { event ->
            when (event.key) {
                Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                    onClick()
                    true
                }
                else -> false
            }
        }

/**
 * For Material3 [Button]s (which already handle touch): activates on the
 * remote's Center key exactly once. Return true consumes the key so the
 * button's own handler cannot fire a second time.
 */
fun Modifier.tvActivate(onClick: () -> Unit): Modifier =
    this.onKeyEvent { event ->
        when (event.key) {
            Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                if (event.type == KeyEventType.KeyDown) onClick()
                true
            }
            else -> false
        }
    }

/**
 * Thick white border around whichever item the TV cursor (D-pad focus) is on.
 * Apply before [tvClickable] / [tvActivate] so the focused item is unmistakable
 * in poster grids, episode pickers and player option chips.
 */
@Composable
fun Modifier.tvFocusBorder(
    width: Dp = 4.dp,
    shape: Shape = RoundedCornerShape(8.dp),
    highlighted: Boolean = false
): Modifier {
    var focused by remember { mutableStateOf(false) }
    val visible = focused || highlighted
    return this
        .onFocusChanged { focused = it.isFocused }
        .border(if (visible) width else 0.dp, if (visible) Color.White else Color.Transparent, shape)
}
