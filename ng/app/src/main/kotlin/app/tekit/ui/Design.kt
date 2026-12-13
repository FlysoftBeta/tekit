package app.tekit.ui

import androidx.compose.ui.unit.dp

/** The spacing steps every page uses; 8dp is the base rhythm and 16dp separates sections. */
internal object Spacing {
    val XSmall = 4.dp
    val Small = 8.dp
    val Medium = 16.dp
    val Large = 24.dp
    val IconSmall = 16.dp
    val IconMedium = 20.dp
    val IconLarge = 28.dp
    val AppIcon = 40.dp
}

/** Settings-style pages stay readable on tablets and foldables instead of stretching full width. */
internal val PageMaxWidth = 720.dp

/** Width reserved for a [DetailRow] label, so values line up down a card. */
internal val DetailLabelWidth = 104.dp
