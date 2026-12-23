package com.mrtt.client.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mrtt.client.MRTTColors
import com.mrtt.client.R
import com.mrtt.client.sortServices
import com.mrtt.client.transportProviderTitle

/**
 * Светящаяся точка-индикатор: отображается только на конфигах и подписках с привязанным аккаунтом.
 */
@Composable
internal fun BoundAccountDot(
    modifier: Modifier = Modifier,
    size: Dp = 14.dp,
    color: Color = MRTTColors.connected,
    description: String = "Привязан серверный аккаунт",
) {
    val transition = rememberInfiniteTransition(label = "boundAccountDot")
    val pulse by transition.animateFloat(
        initialValue = 0.55f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "boundAccountDotPulse",
    )
    Canvas(
        modifier = modifier
            .size(size)
            .semantics { contentDescription = description },
    ) {
        val radius = this.size.minDimension / 2f
        val coreRadius = radius * 0.46f
        drawCircle(
            brush = Brush.radialGradient(
                0f to color.copy(alpha = 0.72f * pulse),
                0.48f to color.copy(alpha = 0.34f * pulse),
                1f to Color.Transparent,
                center = center,
                radius = radius * (0.9f + 0.1f * pulse),
            ),
            radius = radius,
            center = center,
        )
        drawCircle(
            color = color,
            radius = coreRadius,
            center = center,
        )
        drawCircle(
            color = Color.White.copy(alpha = 0.55f),
            radius = coreRadius * 0.34f,
            center = Offset(center.x - coreRadius * 0.28f, center.y - coreRadius * 0.28f),
        )
    }
}

/**
 * Значки привязанных сервисов: VK, MAX, OK. Рядом — сколько аккаунтов добавлено,
 * если это известно ([counts]).
 */
@Composable
internal fun ProviderIcons(
    providers: Collection<String>,
    modifier: Modifier = Modifier,
    counts: Map<String, Int> = emptyMap(),
    size: Dp = 18.dp,
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        sortServices(providers).forEach { provider ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                Icon(
                    painterResource(providerIcon(provider)),
                    contentDescription = transportProviderTitle(provider),
                    tint = Color.Unspecified,
                    modifier = Modifier.size(size),
                )
                counts[provider]?.let {
                    Text("$it", style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1)
                }
            }
        }
    }
}

internal fun providerIcon(provider: String): Int = when (provider) {
    "max" -> R.drawable.ic_provider_max
    "ok" -> R.drawable.ic_provider_ok
    else -> R.drawable.ic_provider_vk
}

internal fun formatBoundProviders(providers: Collection<String>): String =
    providers.distinct()
        .sortedBy { when (it) { "vk" -> 0; "max" -> 1; "ok" -> 2; else -> 3 } }
        .joinToString(" · ") { if (it == "ok") "OK (Beta)" else it.uppercase() }

internal fun formatBoundAccountsSummary(
    accountsByProvider: Map<String, Set<String>>,
    labels: Map<String, String> = emptyMap(),
): String =
    accountsByProvider.entries
        .filter { it.value.isNotEmpty() }
        .sortedBy { when (it.key) { "vk" -> 0; "max" -> 1; "ok" -> 2; else -> 3 } }
        .joinToString(" · ") { (provider, ids) ->
            val pLabel = if (provider == "ok") "OK (Beta)" else provider.uppercase()
            "$pLabel: ${ids.sorted().joinToString(", ") { id -> displayAccountName(id, labels) }}"
        }
