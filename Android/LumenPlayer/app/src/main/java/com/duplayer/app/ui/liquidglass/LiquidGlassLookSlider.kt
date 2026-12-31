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

// Modified from SimpMusic for DuPlayer (2026-12-28).
package com.duplayer.app.ui.liquidglass

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.duplayer.app.ui.str
import kotlin.math.abs

/** How close to the middle the thumb has to come before it is pulled onto it. */
private const val LIQUID_GLASS_SNAP = 0.04f

@Composable
fun LiquidGlassLookSlider(
    stored: Float,
    onCommit: (Float) -> Unit,
) {
    var draft by remember { mutableStateOf<Float?>(null) }
    val latestCommit by rememberUpdatedState(onCommit)
    LaunchedEffect(stored) { draft = null }
    DisposableEffect(Unit) {
        onDispose { draft?.let { latestCommit(it) } }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Slider(
            value = draft ?: stored,
            onValueChange = {
                // The middle pulls the thumb in, so the default look is easy to land on again.
                val snapped = if (abs(it - LiquidGlassLook.DEFAULT) < LIQUID_GLASS_SNAP) LiquidGlassLook.DEFAULT else it
                draft = snapped
                LiquidGlassLook.tint = snapped
            },
            onValueChangeFinished = {
                val value = draft
                draft = null
                value?.let(latestCommit)
            },
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(str("透明", "Clear"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(str("着色", "Tinted"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
