package com.mrtt.client.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mrtt.client.phoneBrandMark
import com.mrtt.client.phoneBrandStyle

/** Значок бренда: логотип на фирменном цвете, без логотипа — название бренда. */
@Composable
internal fun PhoneBrandIcon(brand: String, modifier: Modifier = Modifier, size: Dp = 40.dp) {
    val style = phoneBrandStyle(brand)
    val title = style?.title ?: brand.trim()
    val tile = style?.let { Color(it.tile) } ?: MaterialTheme.colorScheme.surfaceContainerHighest
    val content = when {
        style == null -> MaterialTheme.colorScheme.onSurface
        style.dark -> Color(0xFF111111)
        else -> Color.White
    }
    Box(modifier.size(size).clip(RoundedCornerShape(size * 0.28f)).background(tile), contentAlignment = Alignment.Center) {
        when {
            style != null && style.icon != 0 ->
                Icon(painterResource(style.icon), title, Modifier.size(size * 0.7f), tint = content)
            title.isEmpty() ->
                Icon(Icons.Filled.PhoneAndroid, "Телефон", Modifier.size(size * 0.55f), tint = content)
            else -> {
                val mark = phoneBrandMark(title)
                // Надпись вписана в плитку, поэтому не растёт вместе со шрифтом системы.
                val textSize = size * (1.35f / mark.length).coerceIn(0.15f, 0.4f)
                Text(mark, color = content, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false,
                    fontSize = with(LocalDensity.current) { textSize.toSp() })
            }
        }
    }
}
