package com.mrtt.client.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.mrtt.client.MRTTColors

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
