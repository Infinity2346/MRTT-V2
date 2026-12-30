// SPDX-License-Identifier: GPL-3.0-only
package com.mrtt.client.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Стеклянный диалог в стиле MRTT / Liquid Glass, показываемый при попытке запустить VPN
 * в режиме белого списка без единого выбранного приложения.
 */
@Composable
internal fun MissingAppsGlassOverlay(
    message: String?,
    backdrop: LiquidBackdrop,
    onSelectApps: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val visible = message != null
    var renderedMessage by remember { mutableStateOf(message.orEmpty()) }
    LaunchedEffect(message) {
        if (message != null) renderedMessage = message
    }

    BackHandler(enabled = visible, onBack = onDismiss)

    val cardScale by animateFloatAsState(
        targetValue = if (visible) 1f else 0.92f,
        animationSpec = spring(
            dampingRatio = 0.76f,
            stiffness = Spring.StiffnessMedium,
        ),
        label = "missing apps card scale",
    )

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(180)),
        exit = fadeOut(tween(140)),
        modifier = modifier.fillMaxSize(),
    ) {
        val colors = MaterialTheme.colorScheme
        val isDark = colors.background.luminance() < 0.5f
        val blurEnabled = isLiquidBlurSupported
        val cardShape = RoundedCornerShape(30.dp)
        val rim = rememberLiquidRimRenderer()
        val surfaceTint = if (blurEnabled) {
            if (isDark) colors.surfaceContainer.copy(alpha = 0.72f)
            else Color.White.copy(alpha = 0.80f)
        } else {
            if (isDark) colors.surfaceContainer.copy(alpha = 0.96f)
            else Color.White.copy(alpha = 0.97f)
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = if (isDark) 0.58f else 0.34f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                )
                .padding(horizontal = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .widthIn(max = 360.dp)
                    .fillMaxWidth()
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = {},
                    )
                    .shadow(
                        elevation = if (isDark) 26.dp else 18.dp,
                        shape = cardShape,
                        clip = false,
                        ambientColor = Color.Black.copy(alpha = if (isDark) 0.60f else 0.16f),
                        spotColor = Color.Black.copy(alpha = if (isDark) 0.70f else 0.22f),
                    )
                    .then(
                        if (blurEnabled) {
                            Modifier.drawLiquidBackdrop(
                                backdrop = backdrop,
                                shape = cardShape,
                                effects = {
                                    paddingPx = maxOf(paddingPx, 40.dp.toPx())
                                    vibrancy(1.35f)
                                    blur(20.dp.toPx())
                                    lens(
                                        refractionHeight = 16.dp.toPx(),
                                        refractionAmount = 12.dp.toPx(),
                                    )
                                },
                                layerTransform = {
                                    scaleX = cardScale
                                    scaleY = cardScale
                                },
                                onDrawSurface = { drawRect(surfaceTint) },
                                onDrawFront = {
                                    rim.draw(
                                        scope = this,
                                        shape = cardShape,
                                        color = if (isDark) Color.White.copy(alpha = 0.10f) else Color.Black.copy(alpha = 0.08f),
                                        angleDegrees = -45f,
                                        falloff = 0.25f,
                                        strokeWidth = 0.8.dp,
                                        blendMode = BlendMode.SrcOver,
                                    )
                                    rim.draw(
                                        scope = this,
                                        shape = cardShape,
                                        color = if (isDark) Color.White.copy(alpha = 0.34f) else Color.White.copy(alpha = 0.90f),
                                        angleDegrees = 45f,
                                        falloff = 1.25f,
                                        strokeWidth = 1.15.dp,
                                        blendMode = if (isDark) BlendMode.Plus else BlendMode.SrcOver,
                                    )
                                },
                            )
                        } else {
                            Modifier
                                .graphicsLayer {
                                    scaleX = cardScale
                                    scaleY = cardScale
                                }
                                .clip(cardShape)
                                .background(surfaceTint, cardShape)
                                .border(
                                    width = 1.dp,
                                    color = if (isDark) Color.White.copy(alpha = 0.14f) else colors.outlineVariant,
                                    shape = cardShape,
                                )
                        }
                    ),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp, vertical = 26.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // Фирменная стеклянная иконка: сетка приложений + акцентная отметка выбора.
                    Box(
                        modifier = Modifier.size(76.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            modifier = Modifier
                                .matchParentSize()
                                .background(
                                    Brush.radialGradient(
                                        listOf(
                                            colors.primary.copy(alpha = if (isDark) 0.18f else 0.12f),
                                            Color.Transparent,
                                        )
                                    ),
                                    CircleShape,
                                ),
                        )
                        val badgeShape = RoundedCornerShape(22.dp)
                        Box(
                            modifier = Modifier
                                .size(64.dp)
                                .background(
                                    Brush.verticalGradient(
                                        if (isDark) {
                                            listOf(
                                                colors.primary.copy(alpha = 0.20f),
                                                colors.primary.copy(alpha = 0.08f),
                                            )
                                        } else {
                                            listOf(
                                                colors.primary.copy(alpha = 0.13f),
                                                colors.primary.copy(alpha = 0.06f),
                                            )
                                        }
                                    ),
                                    badgeShape,
                                )
                                .border(
                                    width = 1.dp,
                                    brush = Brush.verticalGradient(
                                        listOf(
                                            colors.primary.copy(alpha = if (isDark) 0.42f else 0.24f),
                                            colors.primary.copy(alpha = if (isDark) 0.12f else 0.08f),
                                        )
                                    ),
                                    shape = badgeShape,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Apps,
                                contentDescription = null,
                                tint = colors.primary,
                                modifier = Modifier.size(30.dp),
                            )
                        }
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .offset(x = (-1).dp, y = (-1).dp)
                                .size(24.dp)
                                .background(colors.primary, CircleShape)
                                .border(
                                    width = 2.dp,
                                    color = if (isDark) colors.surfaceContainer else Color.White,
                                    shape = CircleShape,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Check,
                                contentDescription = null,
                                tint = colors.onPrimary,
                                modifier = Modifier.size(14.dp),
                            )
                        }
                    }

                    Spacer(Modifier.height(14.dp))

                    // Небольшой тег режима.
                    Surface(
                        shape = CircleShape,
                        color = colors.onSurface.copy(alpha = if (isDark) 0.08f else 0.06f),
                        border = BorderStroke(0.75.dp, colors.onSurface.copy(alpha = if (isDark) 0.12f else 0.08f)),
                    ) {
                        Text(
                            text = "Белый список",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }

                    Spacer(Modifier.height(12.dp))

                    Text(
                        text = "Выберите приложения",
                        style = MaterialTheme.typography.titleLarge.copy(fontSize = 20.sp),
                        fontWeight = FontWeight.Bold,
                        color = colors.onSurface,
                        textAlign = TextAlign.Center,
                    )

                    Spacer(Modifier.height(8.dp))

                    val body = renderedMessage.trim().trimEnd('.').ifEmpty {
                        "Нужно выбрать хотя бы одно приложение, чтобы запустить VPN"
                    }
                    Text(
                        text = "$body.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        lineHeight = 20.sp,
                    )

                    Spacer(Modifier.height(20.dp))

                    HorizontalDivider(color = colors.onSurface.copy(alpha = if (isDark) 0.08f else 0.07f))

                    Spacer(Modifier.height(16.dp))

                    Button(
                        onClick = onSelectApps,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = CircleShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.primary,
                            contentColor = colors.onPrimary,
                        ),
                        contentPadding = PaddingValues(horizontal = 20.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center,
                        ) {
                            Text(
                                text = "Выбрать приложения",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(Modifier.width(6.dp))
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.ArrowForward,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))

                    Surface(
                        onClick = onDismiss,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp),
                        shape = CircleShape,
                        color = colors.onSurface.copy(alpha = if (isDark) 0.07f else 0.055f),
                        contentColor = colors.onSurfaceVariant,
                        border = BorderStroke(
                            width = 0.75.dp,
                            color = colors.onSurface.copy(alpha = if (isDark) 0.12f else 0.08f),
                        ),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                text = "Позже",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Medium,
                            )
                        }
                    }
                }
            }
        }
    }
}
