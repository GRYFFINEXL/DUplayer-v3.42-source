/*
 * SimpMusic - https://github.com/maxrave-dev/SimpMusic
 * Copyright (C) 2023-present maxrave-dev and contributors
 *
 * Licensed under the GNU General Public License v3.0 with additional terms
 * under section 7 (see the LICENSE file). In short:
 * - Do not use this code in closed-source or non-GPL software. Any software
 *   that includes it and is distributed must be released, with its full
 *   source code, under the GPL v3.
 * - Keep this notice intact and show "Based on SimpMusic by maxrave-dev"
 *   in the app's About or Credits screen.
 * - Give modified versions a different name, application ID and icon, and do
 *   not use the SimpMusic name or logo.
 * - Do not use this code to train, fine-tune or evaluate AI models.
 *
 * Violations will be reported, including DMCA takedown notices to the
 * hosting service or app store.
 */

// Modified from SimpMusic for DuPlayer (2026-12-28): simplified from SheetSurface in ModalBottomSheet.kt.
package com.duplayer.app.ui.liquidglass

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.background
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import com.kyant.backdrop.backdrops.rememberBackdrop as rememberDrawnBackdrop
import com.kyant.backdrop.highlight.Highlight
import com.kyant.backdrop.shadow.InnerShadow

@Composable
fun GlassSheetSurface(
    modifier: Modifier = Modifier.fillMaxWidth(),
    content: @Composable ColumnScope.() -> Unit,
) {
    val backdrop = LocalAppBackdrop.current
    val shape = RoundedCornerShape(32.dp)
    val outer = Modifier.padding(start = 8.dp, end = 8.dp, bottom = 8.dp).then(modifier)
    if (!LocalLiquidGlassEnabled.current || backdrop == null) {
        Column(outer.clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHigh), content = content)
        return
    }
    val dark = LocalIsDarkTheme.current
    // 面板后面实际看到的是「页面 + 遮罩」，玻璃要采样同样的东西
    val dimmed = rememberDrawnBackdrop(backdrop) { drawPage ->
        drawPage()
        drawRect(Color.Black.copy(alpha = 0.22f))
    }
    Column(
        outer.drawInteractiveGlass(
            isDark = dark,
            backdrop = dimmed,
            layer = null,
            luminance = { 0.5f },
            shape = shape,
            interaction = null,
            highlight = Highlight(width = 1.dp),
            blurScale = 1.2f,
            minScrim = 0.14f,
            maxScrim = 0.24f,
            lensHeight = 20.dp,
            lensAmount = 40.dp,
            innerShadow = InnerShadow(radius = 12.dp, offset = DpOffset.Zero, color = Color.Black.copy(alpha = 0.35f)),
        ),
        content = content,
    )
}
