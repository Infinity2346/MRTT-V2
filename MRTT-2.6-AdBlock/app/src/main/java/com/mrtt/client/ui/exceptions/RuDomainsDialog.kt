package com.mrtt.client.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.mrtt.client.RuDomainLists

/** Один общий список российских сайтов: скачивается сам и целиком добавляется в «мимо VPN». */
@Composable
internal fun RuDomainsDialog(
    available: Int,
    onClose: () -> Unit,
    onAdd: (List<String>) -> Unit,
) {
    var domains by remember { mutableStateOf(RuDomainLists.builtIn) }
    var busy by remember { mutableStateOf(true) }
    var partial by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }

    LaunchedEffect(attempt) {
        busy = true
        try {
            val result = RuDomainLists.download(forceRefresh = attempt > 0)
            domains = result.domains
            partial = result.partial
        } finally {
            busy = false
        }
    }
    val toAdd = domains.take(available.coerceAtLeast(0))

    MrttDialog(
        onDismissRequest = onClose,
        title = { Text("Российские сайты") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Один общий список: госуслуги, банки, магазины, связь, СМИ и самые посещаемые сайты России. " +
                        "Они будут открываться напрямую, мимо VPN.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                if (busy) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text("Скачиваю список…", style = MaterialTheme.typography.bodySmall)
                    }
                } else {
                    Text("Сайтов: ${toAdd.size}", style = MaterialTheme.typography.titleMedium)
                    if (partial) {
                        Text(
                            "Часть списков не скачалась. Можно добавить эти или повторить.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        TextButton(onClick = { attempt++ }) { Text("Повторить") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onAdd(toAdd)
                    onClose()
                },
                enabled = !busy && toAdd.isNotEmpty(),
            ) { Text("Добавить") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Закрыть") } },
    )
}
