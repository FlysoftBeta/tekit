package app.tekit.ui

import androidx.compose.ui.unit.dp

/** The spacing steps every page uses; 8dp is the base rhythm and 24dp separates sections. */
internal object Spacing {
    val XSmall = 4.dp
    val Small = 8.dp
    val Medium = 16.dp
    val Large = 24.dp
    val IconSmall = 18.dp
    val IconMedium = 20.dp
    val IconRow = 22.dp
    val IconHero = 40.dp
    val AppIcon = 40.dp
}

/** Settings-style pages stay readable on tablets and foldables instead of stretching full width. */
internal val PageMaxWidth = 720.dp

/** From this content width on, a page with a secondary column shows both side by side. */
internal val TwoColumnMinWidth = 760.dp
internal val TwoColumnMaxWidth = 1200.dp

/** From this window width on, the navigation is a rail instead of a bottom bar. */
internal val RailMinWidth = 600.dp
