package com.duplayer.app.ui.liquidglass

import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector

val LocalIsDarkTheme = staticCompositionLocalOf { true }
val LocalLiquidGlassEnabled = staticCompositionLocalOf { true }

@Composable
fun RippleIconButton(imageVector: ImageVector, tint: Color = Color.White, onClick: () -> Unit) {
    IconButton(onClick = onClick) { Icon(imageVector, contentDescription = null, tint = tint) }
}
