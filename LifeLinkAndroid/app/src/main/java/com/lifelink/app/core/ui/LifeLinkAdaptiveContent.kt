package com.lifelink.app.core.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Centers readable screen content while keeping compact layouts edge-to-edge enough
 * for phones and limiting line length on tablets, foldables, and desktop windows.
 */
@Composable
fun LifeLinkAdaptiveContent(
    modifier: Modifier = Modifier,
    compactMaxWidth: androidx.compose.ui.unit.Dp = 760.dp,
    expandedMaxWidth: androidx.compose.ui.unit.Dp = 1040.dp,
    content: @Composable (Modifier) -> Unit,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val horizontalPadding = when {
            maxWidth < 360.dp -> 12.dp
            maxWidth < 600.dp -> 16.dp
            maxWidth < 840.dp -> 24.dp
            else -> 32.dp
        }
        val contentMaxWidth = if (maxWidth < 600.dp) compactMaxWidth else expandedMaxWidth
        val contentModifier = Modifier
            .align(Alignment.TopCenter)
            .widthIn(max = contentMaxWidth)
            .fillMaxSize()
            .padding(horizontal = horizontalPadding)
        content(contentModifier)
    }
}
