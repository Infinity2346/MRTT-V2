package com.mrtt.client.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ProvideTextStyle
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

@Composable
internal fun MrttMenu(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismissRequest,
        modifier = modifier.heightIn(max = 420.dp),
        shape = MaterialTheme.shapes.large,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        tonalElevation = 0.dp,
        content = content,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun MrttDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable RowScope.() -> Unit,
    dismissButton: @Composable RowScope.() -> Unit = {},
) {
    val theme = MaterialTheme.colorScheme
    val isDark = theme.background.luminance() < 0.5f
    val maxHeight = (LocalConfiguration.current.screenHeightDp - 40).coerceAtLeast(160).dp
    val borderBrush = Brush.verticalGradient(
        if (isDark) listOf(Color.White.copy(alpha = 0.20f), Color.White.copy(alpha = 0.06f))
        else listOf(Color.White.copy(alpha = 0.90f), theme.outlineVariant.copy(alpha = 0.55f))
    )
    Dialog(onDismissRequest, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth(.92f).heightIn(max = maxHeight).onKeyEvent {
                if (it.key != Key.Escape) return@onKeyEvent false
                if (it.type == KeyEventType.KeyUp) onDismissRequest()
                true
            },
            shape = MaterialTheme.shapes.extraLarge,
            color = theme.surfaceContainer.copy(alpha = if (isDark) 0.95f else 0.97f),
            contentColor = theme.onSurface,
            border = BorderStroke(1.dp, borderBrush),
        ) {
            Column(Modifier.padding(horizontal = 18.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ProvideTextStyle(MaterialTheme.typography.titleMedium) { title() }
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                    ProvideTextStyle(MaterialTheme.typography.bodyMedium) { text() }
                }
                // С крупным шрифтом кнопки переходят на вторую строку, а не обрезаются.
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.End)) {
                    dismissButton()
                    confirmButton()
                }
            }
        }
    }
}
