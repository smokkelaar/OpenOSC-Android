@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)

package org.openosc.android.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

@Composable
fun SectionTitle(text: String) {
    Text(text, color = Palette.textDim, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp, bottom = 2.dp))
}

@Composable
fun Choice(text: String, selected: Boolean, color: Color = Palette.accent, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        onClick = onClick,
        label = { Text(text, fontSize = 13.sp) },
        colors = FilterChipDefaults.filterChipColors(
            selectedContainerColor = color.copy(alpha = 0.25f),
            selectedLabelColor = color,
        ),
        modifier = Modifier.padding(end = 6.dp),
    )
}

@Composable
fun <T> ChoiceRow(label: String?, options: List<T>, selected: T, name: (T) -> String, color: Color = Palette.accent, onSelect: (T) -> Unit) {
    Column {
        if (label != null) SectionTitle(label)
        FlowRow {
            for (o in options) Choice(name(o), o == selected, color) { onSelect(o) }
        }
    }
}

@Composable
fun Stepper(label: String, value: String, color: Color = Palette.text, onMinus: () -> Unit, onPlus: () -> Unit, extra: (@Composable () -> Unit)? = null) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
        Text(label, color = Palette.textDim, fontSize = 13.sp, modifier = Modifier.width(86.dp))
        SmallButton("−", onMinus)
        Text(
            value,
            color = color,
            fontFamily = FontFamily.Monospace,
            fontSize = 15.sp,
            modifier = Modifier.defaultMinSize(minWidth = 96.dp).padding(horizontal = 8.dp),
        )
        SmallButton("+", onPlus)
        if (extra != null) {
            Spacer(Modifier.width(8.dp))
            extra()
        }
    }
}

@Composable
fun SmallButton(text: String, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp), modifier = Modifier.height(36.dp)) {
        Text(text, fontSize = 16.sp)
    }
}

@Composable
fun ActionButton(text: String, color: Color = Palette.accent, onClick: () -> Unit) {
    FilledTonalButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp), modifier = Modifier.height(40.dp).padding(end = 6.dp)) {
        Text(text, color = color, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
    }
}

/** Between two steps of a held button: slow enough for the link to the meter to keep up. */
private const val REPEAT_MS = 160L

/**
 * A narrow button for crowded rows (the scope's transport row): no Material minimum width,
 * tight padding, one line. [label] is what TalkBack says for a button that shows only a sign.
 * [repeat]: holding the button keeps stepping, like turning a knob.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CompactButton(text: String, color: Color = Palette.accent, filled: Boolean = true, label: String? = null, padding: Dp = 9.dp, repeat: Boolean = false, onClick: () -> Unit) {
    val shape = RoundedCornerShape(18.dp)
    val base = Modifier.height(36.dp).clip(shape)
    val styled = if (filled) base.background(Palette.surfaceHigh, shape) else base.border(1.dp, Palette.gridStrong, shape)
    val spoken = if (label != null) Modifier.semantics { contentDescription = label } else Modifier
    val press = if (repeat) {
        val step by rememberUpdatedState(onClick)
        val source = remember { MutableInteractionSource() }
        val pressed by source.collectIsPressedAsState()
        var held by remember { mutableStateOf(false) }
        LaunchedEffect(held, pressed) {
            if (!pressed) held = false
            while (held) {
                step()
                delay(REPEAT_MS)
            }
        }
        Modifier.combinedClickable(interactionSource = source, indication = LocalIndication.current, onLongClick = { held = true }, onClick = onClick)
    } else {
        Modifier.clickable(onClick = onClick)
    }
    Box(styled.then(press).then(spoken).padding(horizontal = padding), contentAlignment = Alignment.Center) {
        Text(text, color = color, fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1, softWrap = false)
    }
}

@Composable
fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    // The whole row toggles (a bigger target, and one node for TalkBack).
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .toggleable(value = checked, role = androidx.compose.ui.semantics.Role.Switch, onValueChange = onChange)
            .padding(vertical = 2.dp),
    ) {
        Text(label, color = Palette.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
fun Tag(text: String, color: Color, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .background(color.copy(alpha = 0.18f), RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(text, color = color, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
    }
}

@Composable
fun Panel(title: String, onClose: () -> Unit, content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .background(Palette.surface, RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = Palette.text, modifier = Modifier.weight(1f))
            androidx.compose.material3.TextButton(onClick = onClose) { Text("Close") }
        }
        content()
    }
}

/** Collects a flow that may not exist yet (no connection): null until it does. */
@Composable
fun <T> collectOrNull(flow: StateFlow<T?>?): T? {
    val f = remember(flow) { flow ?: MutableStateFlow<T?>(null) }
    return f.collectAsState().value
}
