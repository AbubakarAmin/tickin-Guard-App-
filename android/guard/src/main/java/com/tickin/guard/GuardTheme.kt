package com.tickin.guard

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val GuardColors = lightColorScheme(
    primary = Color(0xFF176B58),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFD8F2E8),
    onPrimaryContainer = Color(0xFF073B31),
    secondary = Color(0xFF52645D),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFE0E9E3),
    background = Color(0xFFF5F7F4),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFE9EFEB),
    onSurface = Color(0xFF17211D),
    onSurfaceVariant = Color(0xFF52615A),
    error = Color(0xFFB3261E),
    errorContainer = Color(0xFFF9DEDC)
)

@Composable
fun GuardTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = GuardColors,
        content = content
    )
}
