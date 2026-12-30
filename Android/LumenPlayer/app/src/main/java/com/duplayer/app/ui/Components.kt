package com.duplayer.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.duplayer.app.ui.glass.GlassRole
import com.duplayer.app.ui.glass.liquidGlass

@Composable
fun GlassCard(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = Color.White.copy(0.045f),
        border = BorderStroke(1.dp, Color.White.copy(0.085f)),
        modifier = Modifier.fillMaxWidth()
            .liquidGlass(GlassRole.Sheet, RoundedCornerShape(18.dp))
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (icon != null) {
                    Box(
                        Modifier.size(28.dp).background(
                            Brush.linearGradient(listOf(Violet.copy(0.35f), Cyan.copy(0.25f))),
                            RoundedCornerShape(9.dp)
                        ), contentAlignment = Alignment.Center
                    ) {
                        Icon(icon, null, tint = Cyan, modifier = Modifier.size(16.dp))
                    }
                    Spacer(Modifier.width(10.dp))
                }
                Text(title, fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Cyan)
            }
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
fun SwitchRow(
    label: String,
    desc: String? = null,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, fontSize = 13.sp, color = Color.White)
            if (desc != null) Text(desc, fontSize = 10.sp, color = Muted, modifier = Modifier.padding(top = 2.dp))
        }
        Switch(
            checked = checked, onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.Black, checkedTrackColor = Cyan,
                uncheckedThumbColor = Muted, uncheckedTrackColor = Color.White.copy(0.12f)
            )
        )
    }
}

@Composable
fun SliderRow(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    steps: Int = 0,
    onFinish: (() -> Unit)? = null,
    onChange: (Float) -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, fontSize = 12.sp, color = Color.White)
            Text(valueText, fontSize = 12.sp, color = Cyan, fontWeight = FontWeight.Bold)
        }
        Slider(
            value = value, onValueChange = onChange,
            valueRange = range, steps = steps,
            onValueChangeFinished = { onFinish?.invoke() },
            colors = SliderDefaults.colors(
                thumbColor = Cyan, activeTrackColor = Cyan,
                inactiveTrackColor = Color.White.copy(0.15f)
            ),
            modifier = Modifier.height(28.dp)
        )
    }
}

@Composable
fun <T> ChoiceRow(
    label: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit
) {
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clickable { open = true }.padding(vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 13.sp, color = Color.White, modifier = Modifier.weight(1f))
        Text(
            options.firstOrNull { it.first == selected }?.second ?: "—",
            fontSize = 12.sp, color = Cyan
        )
        Icon(Icons.Default.ChevronRight, null, tint = Muted, modifier = Modifier.size(18.dp))
    }
    if (open) {
        AlertDialog(
            onDismissRequest = { open = false },
            containerColor = Surface,
            title = { Text(label, fontSize = 15.sp, color = Color.White) },
            text = {
                Column {
                    options.forEach { (v, name) ->
                        Row(
                            Modifier.fillMaxWidth().clickable { onSelect(v); open = false }
                                .padding(vertical = 11.dp, horizontal = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(name, fontSize = 13.sp,
                                color = if (v == selected) Cyan else Color.White,
                                modifier = Modifier.weight(1f))
                            if (v == selected) Icon(Icons.Default.Check, null, tint = Cyan,
                                modifier = Modifier.size(18.dp))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { open = false }) { Text(str("关闭", "Close"), color = Cyan) }
            }
        )
    }
}

@Composable
fun ClickRow(label: String, value: String = "", onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onClick() }.padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 13.sp, color = Color.White, modifier = Modifier.weight(1f))
        if (value.isNotEmpty()) Text(value, fontSize = 11.sp, color = Muted)
        Icon(Icons.Default.ChevronRight, null, tint = Muted, modifier = Modifier.size(18.dp))
    }
}
