package com.mrtt.client.ui

import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.VpnKey
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mrtt.client.AppDns
import com.mrtt.client.AppModes
import com.mrtt.client.SettingsStore

/** Иконка режима приложения. */
internal fun appModeIcon(id: String): ImageVector = when (id) {
    AppModes.TUNNEL_ADBLOCK -> Icons.Filled.Shield
    AppModes.TUNNEL -> Icons.Filled.VpnKey
    AppModes.ADBLOCK -> Icons.Filled.Block
    else -> Icons.Filled.Public
}

/** Мини-окно по долгому нажатию на приложение. */
@Composable
internal fun AppModeDialog(
    appName: String,
    current: String,
    adBlockEnabled: Boolean = true,
    currentDns: String = "",
    onSelect: (String) -> Unit,
    onSelectDns: (String?) -> Unit = {},
    onClose: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val supportsPerAppDns = Build.VERSION.SDK_INT >= 29
    val (dnsChoice, dnsCustom) = remember(currentDns) { profileDnsChoice(currentDns) }
    val pickerOptions = remember { listOf("" to "По умолчанию") + dnsOptions }
    val dnsSummary = remember(currentDns) { AppDns.summary(currentDns) }
    var editingCustomDns by remember { mutableStateOf(false) }
    MrttDialog(
        onDismissRequest = onClose,
        title = { Text(appName, fontWeight = FontWeight.SemiBold, maxLines = 1) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (!adBlockEnabled) {
                    Text(
                        "Общий AdBlock сейчас выключен — он включится автоматически при выборе режима с AdBlock.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                }
                AppModes.options.forEach { option ->
                    val selected = option.id == current
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .background(
                                if (selected) colors.primary.copy(alpha = 0.12f) else colors.surfaceVariant.copy(alpha = 0.35f),
                                RoundedCornerShape(16.dp),
                            )
                            .clickable {
                                onSelect(option.id)
                                onClose()
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier.size(36.dp).background(
                                if (selected) colors.primary else colors.surfaceVariant,
                                RoundedCornerShape(12.dp),
                            ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                appModeIcon(option.id), contentDescription = null,
                                tint = if (selected) colors.onPrimary else colors.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                            Text(option.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
                            Text(
                                option.description, style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                        if (selected) Icon(Icons.Filled.Check, contentDescription = null, tint = colors.primary)
                    }
                }
                HorizontalDivider(modifier = Modifier.padding(top = 6.dp, bottom = 2.dp))
                Text(
                    "DNS для приложения",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                MrttChoice(
                    title = "DNS",
                    selected = dnsChoice,
                    options = pickerOptions,
                    enabled = supportsPerAppDns,
                ) { picked ->
                    if (picked == "custom") {
                        editingCustomDns = true
                    } else if (picked.isEmpty()) {
                        onSelectDns(null)
                    } else {
                        onSelectDns(picked)
                    }
                }
                Text(
                    text = dnsSummary
                        ?: "Используется обычный DNS туннеля (или сети в режиме без VPN). Свой вариант действует только на это приложение.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = if (dnsSummary != null) 2 else 3,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!supportsPerAppDns) {
                    Text(
                        "Отдельный DNS для одного приложения поддерживается на Android 10 и новее.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.error,
                    )
                } else if (currentDns.isNotEmpty() && current == AppModes.DIRECT) {
                    Text(
                        "Сейчас приложение идёт напрямую — отдельный DNS начнёт работать в режиме «VPN + AdBlock», «Только VPN» или «Только AdBlock».",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.error,
                    )
                } else if (currentDns.isNotEmpty() && current == AppModes.ADBLOCK) {
                    Text(
                        "Отдельный DNS этого приложения работает через локальный фильтр, только пока VPN-туннель не запущен. " +
                            "Пока туннель работает, DNS приложения идёт мимо MRTT (Android даёт таким приложениям прямой доступ в сеть).",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.error,
                    )
                }
                if (supportsPerAppDns && currentDns.isNotEmpty()) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (dnsChoice == "custom") {
                            TextButton(onClick = { editingCustomDns = true }) { Text("Изменить адрес") }
                        }
                        TextButton(onClick = { onSelectDns(null) }) { Text("Сбросить") }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onClose) { Text("Закрыть") } },
    )
    if (editingCustomDns) {
        var input by remember(dnsCustom) { mutableStateOf(dnsCustom) }
        val normalized = SettingsStore.normalizeCustomDns(input)
        MrttDialog(
            onDismissRequest = { editingCustomDns = false },
            title = { Text("DNS для $appName", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it.take(2048) },
                    label = { Text("Адреса DNS") },
                    supportingText = { Text("IP, udp://, tcp://, tls:// или https://. Несколько адресов через запятую.") },
                    modifier = Modifier.fillMaxWidth(),
                    minLines = 2,
                )
            },
            confirmButton = {
                Button(enabled = normalized.isNotBlank(), onClick = {
                    val value = profileDnsValue("custom", normalized)
                    onSelectDns(value.ifEmpty { null })
                    editingCustomDns = false
                }) { Text("Сохранить") }
            },
            dismissButton = {
                TextButton(onClick = { editingCustomDns = false }) { Text("Отмена") }
            },
        )
    }
}
