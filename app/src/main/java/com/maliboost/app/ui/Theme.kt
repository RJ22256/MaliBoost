package com.maliboost.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

object Mb {
    val Bg = Color(0xFF070A14)
    val Surface = Color(0xFF111729)
    val Surface2 = Color(0xFF182038)
    val Stroke = Color(0x1FFFFFFF)
    val Accent = Color(0xFF32D4FF)
    val Accent2 = Color(0xFF7C5CFF)
    val Good = Color(0xFF3DDC97)
    val Warn = Color(0xFFFFB547)
    val Text = Color(0xFFE8ECF8)
    val Muted = Color(0xFF8A93AD)
    val Gradient = Brush.linearGradient(listOf(Accent2, Accent))
}

@Composable
fun MaliBoostTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Mb.Accent, secondary = Mb.Accent2, background = Mb.Bg,
            surface = Mb.Surface, onSurface = Mb.Text, onBackground = Mb.Text,
        ),
        content = content,
    )
}

@Composable
fun Card(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(Mb.Surface)
            .border(BorderStroke(1.dp, Mb.Stroke), RoundedCornerShape(22.dp))
            .padding(18.dp),
        content = content,
    )
}

@Composable
fun SectionLabel(text: String) {
    Text(
        text.uppercase(), color = Mb.Muted, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.2.sp, modifier = Modifier.padding(top = 14.dp, bottom = 8.dp),
    )
}

@Composable
fun Segmented(
    options: List<String>, selected: Int, onSelect: (Int) -> Unit,
    enabled: List<Boolean> = options.map { true },
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Mb.Surface2)
            .padding(3.dp),
    ) {
        options.forEachIndexed { i, label ->
            val on = i == selected
            Box(
                Modifier
                    .weight(1f)
                    .clip(RoundedCornerShape(11.dp))
                    .then(if (on) Modifier.background(Mb.Gradient) else Modifier)
                    .clickable(enabled = enabled[i]) { onSelect(i) }
                    .alpha(if (enabled[i]) 1f else 0.4f)
                    .padding(vertical = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label, fontSize = 13.sp, textAlign = TextAlign.Center,
                    color = if (on) Color.Black else Mb.Text,
                    fontWeight = if (on) FontWeight.Bold else FontWeight.Medium,
                )
            }
        }
    }
}

@Composable
fun ToggleRow(title: String, subtitle: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clickable { onChange(!checked) }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Mb.Text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            if (subtitle != null) Text(subtitle, color = Mb.Muted, fontSize = 12.sp)
        }
        Switch(
            checked = checked, onCheckedChange = onChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White, checkedTrackColor = Mb.Accent2,
                uncheckedTrackColor = Mb.Surface2, uncheckedBorderColor = Mb.Stroke,
            ),
        )
    }
}

@Composable
fun GradientButton(text: String, modifier: Modifier = Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        modifier
            .clip(RoundedCornerShape(18.dp))
            .background(if (enabled) Mb.Gradient else Brush.linearGradient(listOf(Mb.Surface2, Mb.Surface2)))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(vertical = 17.dp, horizontal = 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, color = if (enabled) Color.Black else Mb.Muted, fontSize = 16.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun OutlineButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .border(BorderStroke(1.dp, Mb.Stroke), RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 11.dp, horizontal = 16.dp),
        contentAlignment = Alignment.Center,
    ) { Text(text, color = Mb.Text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold) }
}

@Composable
fun StatusDot(ok: Boolean) {
    Box(
        Modifier
            .width(10.dp)
            .height(10.dp)
            .clip(RoundedCornerShape(5.dp))
            .background(if (ok) Mb.Good else Mb.Warn)
    )
}

@Composable
fun StepRow(done: Boolean, title: String, detail: String, action: String?, onAction: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        StatusDot(done)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = Mb.Text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(detail, color = Mb.Muted, fontSize = 12.sp)
        }
        if (!done && action != null) OutlineButton(action, onClick = onAction)
    }
}

@Composable
fun Stat(value: String, label: String, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Text(value, color = Mb.Text, fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Text(label, color = Mb.Muted, fontSize = 11.sp)
    }
}
